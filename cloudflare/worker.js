export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const ADMIN_SECRET = String(env.ORANGEPOS_HQ_ADMIN_SECRET || "");
    const adminSecretConfigured = ADMIN_SECRET.length > 0;
    const isAdminSecret = (value) => adminSecretConfigured && typeof value === "string" && value.length > 0 && value === ADMIN_SECRET;
    const noStoreHeaders = {
      "Cache-Control": "no-store, no-cache, must-revalidate, max-age=0",
      "Pragma": "no-cache",
      "Expires": "0"
    };
    const jsonResponse = (data, status = 200) => new Response(JSON.stringify(data), {
      status,
      headers: { "Content-Type": "application/json; charset=utf-8", ...noStoreHeaders }
    });
    const MODULE_KEYS = ["dual", "invoice", "delivery"];
    const validModule = (value) => MODULE_KEYS.includes(value);
    const validStoreId = (value) => typeof value === "string" && /^[A-Za-z0-9_-]{1,80}$/.test(value);
    const getTaipeiModuleLicense = (machineCode, now = new Date()) => {
      const parts = Object.fromEntries(new Intl.DateTimeFormat("en-US", {
        timeZone: "Asia/Taipei", year: "numeric", month: "2-digit", day: "2-digit", weekday: "short"
      }).formatToParts(now).map(({ type, value }) => [type, value]));
      const weekdayNumber = { Mon: 1, Tue: 2, Wed: 3, Thu: 4, Fri: 5, Sat: 6, Sun: 7 }[parts.weekday];
      const monthDay = Number(`${parts.month}${parts.day}`);
      return { code: String(monthDay * weekdayNumber + Number(machineCode)), date: `${parts.year}-${parts.month}-${parts.day}` };
    };
    const sha256Hex = async (value) => {
      const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
      return Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0")).join("");
    };
    const moduleSnapshot = (record) => Object.fromEntries(MODULE_KEYS.map((module) => {
      const released = record.moduleReleases?.[module] === true;
      // Keep licenseVerified=true only for compatibility with already-installed clients.
      return [module, { licenseVerified: true, released, enabled: released }];
    }));
    const routeCacheKey = (storeId) => new Request(new URL(`/__orange_route_cache/${encodeURIComponent(storeId)}`, url.origin).toString());
    const invalidateRouteCache = async (storeId) => {
      await caches.default.delete(routeCacheKey(storeId));
    };
    const getRouteRecord = async (storeId) => {
      const cacheKey = routeCacheKey(storeId);
      const cached = await caches.default.match(cacheKey);
      if (cached) return await cached.text();
      const raw = await env.ROUTES_KV.get(`store:${storeId}`);
      if (raw) {
        await caches.default.put(cacheKey, new Response(raw, {
          headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "public, max-age=60" }
        }));
      }
      return raw;
    };

    if (url.pathname === "/api/update-tunnel" && request.method === "POST") {
      try {
        const body = await request.json();
        if (!isAdminSecret(body.secret) || !validStoreId(body.storeId) || typeof body.tunnelUrl !== "string") {
          return new Response(JSON.stringify({ ok: false, error: "驗證失敗或參數缺漏" }), { status: 401 });
        }
        let suppliedTunnel;
        try { suppliedTunnel = new URL(body.tunnelUrl); } catch (_) { return jsonResponse({ ok: false, error: "Tunnel URL 格式無效" }, 400); }
        if (suppliedTunnel.protocol !== "https:" || suppliedTunnel.username || suppliedTunnel.password) return jsonResponse({ ok: false, error: "Tunnel URL 必須是安全 HTTPS 網址" }, 400);
        const cleanUrl = suppliedTunnel.toString().replace(/\/$/, "");
        const key = `store:${body.storeId}`;
        let previous = {};
        const previousRaw = await env.ROUTES_KV.get(key);
        if (previousRaw) {
          try { previous = JSON.parse(previousRaw) || {}; } catch (_) { previous = {}; }
        }
        const suppliedMachineCode = typeof body.machineCode === "string" && /^\d{4}$/.test(body.machineCode) ? body.machineCode : "";
        const previousWriteMs = Date.parse(previous.updatedAt || "");
        if (previous.tunnelUrl === cleanUrl && (!suppliedMachineCode || suppliedMachineCode === previous.machineCode) && Number.isFinite(previousWriteMs) && Date.now() - previousWriteMs < 3600000) {
          return jsonResponse({ ok: true, cached: true });
        }
        const suppliedStoreName = typeof body.storeName === "string" ? body.storeName.trim() : "";
        const record = {
          tunnelUrl: cleanUrl,
          enabled: body.enabled !== false,
          updatedAt: new Date().toISOString()
        };
        if (previous.storeName || suppliedStoreName) {
          record.storeName = previous.storeName || suppliedStoreName;
        }
        if (typeof previous.contactName === "string") record.contactName = previous.contactName;
        if (typeof previous.contactPhone === "string") record.contactPhone = previous.contactPhone;
        if (suppliedMachineCode) record.machineCode = suppliedMachineCode;
        for (const key of ["moduleLicenses", "moduleReleases", "moduleReleaseUpdatedAt", "moduleEntitlementClients"]) {
          if (previous[key] !== undefined) record[key] = previous[key];
        }
        await env.ROUTES_KV.put(key, JSON.stringify(record));
        await invalidateRouteCache(body.storeId);
        return new Response(JSON.stringify({ ok: true, storeId: body.storeId, tunnelUrl: cleanUrl }), {
          headers: { "Content-Type": "application/json" }
        });
      } catch (e) {
        return new Response(JSON.stringify({ ok: false, error: e.message }), { status: 500 });
      }
    }

    if (url.pathname === "/api/toggle") {
      if (request.method !== "POST") return new Response("Method Not Allowed", { status: 405, headers: { "Allow": "POST", ...noStoreHeaders } });
      let body;
      try { body = await request.json(); } catch (_) { return jsonResponse({ ok: false, error: "JSON 格式錯誤" }, 400); }
      if (!isAdminSecret(body.secret)) return jsonResponse({ ok: false, error: "管理密碼錯誤或尚未設定管理密鑰" }, adminSecretConfigured ? 401 : 503);
      const storeId = body.storeId;
      const enabled = body.enabled;
      if (!validStoreId(storeId) || typeof enabled !== "boolean") return jsonResponse({ ok: false, error: "分店或開關值無效" }, 400);
      const raw = await env.ROUTES_KV.get(`store:${storeId}`);
      if (!raw) return jsonResponse({ ok: false, error: "找不到該分店資料" }, 404);
      const data = JSON.parse(raw);
      data.enabled = enabled;
      await env.ROUTES_KV.put(`store:${storeId}`, JSON.stringify(data));
      await invalidateRouteCache(storeId);
      return jsonResponse({ ok: true, storeId, enabled });
    }

    if (url.pathname === "/hq" && request.method === "GET") {
      const authorization = request.headers.get("Authorization") || "";
      const suppliedSecret = authorization.replace(/^Bearer\s+/i, "");
      if (authorization) {
        if (!isAdminSecret(suppliedSecret)) return jsonResponse({ ok: false, error: "管理密碼錯誤或尚未設定管理密鑰" }, adminSecretConfigured ? 401 : 503);
        try {
          const stores = [];
          let cursor;
          while (true) {
            const page = await env.ROUTES_KV.list({ prefix: "store:", ...(cursor ? { cursor } : {}) });
            for (const key of page.keys || []) {
              const raw = await env.ROUTES_KV.get(key.name);
              if (!raw) continue;
              try {
                const record = JSON.parse(raw);
                stores.push({
                  storeId: key.name.slice("store:".length),
                  storeName: typeof record.storeName === "string" && record.storeName.trim() ? record.storeName.trim() : key.name.slice("store:".length),
                  contactName: typeof record.contactName === "string" ? record.contactName.trim() : "",
                  contactPhone: typeof record.contactPhone === "string" ? record.contactPhone.trim() : "",
                  modules: Object.fromEntries(MODULE_KEYS.map((module) => [module, {
                    released: record.moduleReleases?.[module] === true
                  }])) ,
                  hasTunnelUrl: typeof record.tunnelUrl === "string" && record.tunnelUrl.trim().length > 0,
                  enabled: record.enabled !== false,
                  updatedAt: record.updatedAt || null
                });
              } catch (_) { /* Ignore malformed KV entries without failing the dashboard. */ }
            }
            if (page.list_complete || !page.cursor) break;
            cursor = page.cursor;
          }
          stores.sort((a, b) => a.storeId.localeCompare(b.storeId));
          return jsonResponse({ ok: true, stores });
        } catch (e) {
          return jsonResponse({ ok: false, error: e.message || "讀取分店資料失敗" }, 500);
        }
      }
      return new Response(HQ_HTML, {
        headers: { "Content-Type": "text/html; charset=utf-8", ...noStoreHeaders }
      });
    }

    if (url.pathname === "/api/module-license/issue" && request.method === "POST") {
      return jsonResponse({ ok: false, error: "此舊端點已停用" }, 410);
    }

    // Backward-compatible no-op for older clients: no authorization code is checked.
    if (url.pathname === "/api/module-license/validate" && request.method === "POST") {
      let body;
      try { body = await request.json(); } catch (_) { return jsonResponse({ ok: false, error: "JSON 格式錯誤" }, 400); }
      if (!validStoreId(body.storeId) || !validModule(body.module)) return jsonResponse({ ok: false, error: "分店或模組代號無效" }, 400);
      const raw = await env.ROUTES_KV.get(`store:${body.storeId}`);
      if (!raw) return jsonResponse({ ok: false, error: "找不到該分店資料" }, 404);
      const record = JSON.parse(raw);
      const machineCode = typeof body.machineCode === "string" && /^\d{4}$/.test(body.machineCode) ? body.machineCode : "";
      const verifiedAt = new Date().toISOString();
      const deviceTokenBytes = crypto.getRandomValues(new Uint8Array(32));
      const deviceToken = Array.from(deviceTokenBytes, (byte) => byte.toString(16).padStart(2, "0")).join("");
      if (machineCode) {
        record.machineCode = machineCode;
        record.moduleEntitlementClients = { ...(record.moduleEntitlementClients || {}), [machineCode]: {
          tokenHash: await sha256Hex(deviceToken), updatedAt: verifiedAt
        } };
        await env.ROUTES_KV.put(`store:${body.storeId}`, JSON.stringify(record));
        await invalidateRouteCache(body.storeId);
      }
      return jsonResponse({ ok: true, storeId: body.storeId, module: body.module, machineCode, modules: moduleSnapshot(record), verifiedAt, deviceToken, authorizationRequired: false });
    }

    if (url.pathname === "/api/module-release" && request.method === "POST") {
      let body;
      try { body = await request.json(); } catch (_) { return jsonResponse({ ok: false, error: "JSON 格式錯誤" }, 400); }
      if (!isAdminSecret(body.secret)) return jsonResponse({ ok: false, error: "管理密碼錯誤或尚未設定管理密鑰" }, adminSecretConfigured ? 401 : 503);
      if (!validStoreId(body.storeId) || !validModule(body.module) || typeof body.enabled !== "boolean") return jsonResponse({ ok: false, error: "分店、模組或開關值無效" }, 400);
      const raw = await env.ROUTES_KV.get(`store:${body.storeId}`);
      if (!raw) return jsonResponse({ ok: false, error: "找不到該分店資料" }, 404);
      const record = JSON.parse(raw);
      record.moduleReleases = { ...(record.moduleReleases || {}), [body.module]: body.enabled };
      record.moduleReleaseUpdatedAt = new Date().toISOString();
      await env.ROUTES_KV.put(`store:${body.storeId}`, JSON.stringify(record));
      await invalidateRouteCache(body.storeId);
      return jsonResponse({ ok: true, storeId: body.storeId, module: body.module, released: body.enabled, enabled: body.enabled, modules: moduleSnapshot(record), updatedAt: record.moduleReleaseUpdatedAt });
    }

    if (url.pathname === "/api/module-entitlements" && request.method === "GET") {
      const storeId = url.searchParams.get("store") || "";
      const machineCode = url.searchParams.get("machineCode") || "";
      if (!validStoreId(storeId) || (machineCode && !/^\d{4}$/.test(machineCode))) return jsonResponse({ ok: false, error: "分店代號或機器碼格式無效" }, 400);
      const raw = await env.ROUTES_KV.get(`store:${storeId}`);
      if (!raw) return jsonResponse({ ok: false, error: "找不到該分店資料" }, 404);
      const record = JSON.parse(raw);
      return jsonResponse({ ok: true, storeId, machineCode, modules: moduleSnapshot(record), updatedAt: record.moduleReleaseUpdatedAt || null, syncedAt: new Date().toISOString() });
    }

    if (url.pathname === "/api/add-store" && request.method === "POST") {
      let body;
      try { body = await request.json(); } catch (_) { return jsonResponse({ ok: false, error: "JSON 格式錯誤" }, 400); }
      if (!isAdminSecret(body.secret)) return jsonResponse({ ok: false, error: "管理密碼錯誤或尚未設定管理密鑰" }, adminSecretConfigured ? 401 : 503);
      if (!validStoreId(body.storeId)) {
        return jsonResponse({ ok: false, error: "分店代號格式錯誤" }, 400);
      }
      const storeName = typeof body.storeName === "string" ? body.storeName.trim() : "";
      const contactName = typeof body.contactName === "string" ? body.contactName.trim() : "";
      const contactPhone = typeof body.contactPhone === "string" ? body.contactPhone.trim() : "";
      if (!storeName || storeName.length > 100 || contactName.length > 100 || contactPhone.length > 40) {
        return jsonResponse({ ok: false, error: "請填寫有效門市名稱；聯絡人最多 100 字、電話最多 40 字" }, 400);
      }
      const key = `store:${body.storeId}`;
      if (await env.ROUTES_KV.get(key)) return jsonResponse({ ok: false, error: "此 Store ID 已存在" }, 409);
      await env.ROUTES_KV.put(key, JSON.stringify({
        tunnelUrl: "",
        enabled: false,
        updatedAt: null,
        storeName,
        contactName,
        contactPhone
      }));
      await invalidateRouteCache(body.storeId);
      return jsonResponse({ ok: true, storeId: body.storeId });
    }

    if (url.pathname === "/api/update-store-info" && request.method === "POST") {
      let body;
      try { body = await request.json(); } catch (_) { return jsonResponse({ ok: false, error: "JSON 格式錯誤" }, 400); }
      if (!isAdminSecret(body.secret)) return jsonResponse({ ok: false, error: "管理密碼錯誤或尚未設定管理密鑰" }, adminSecretConfigured ? 401 : 503);
      if (!validStoreId(body.storeId)) {
        return jsonResponse({ ok: false, error: "分店代號格式錯誤" }, 400);
      }
      const storeName = typeof body.storeName === "string" ? body.storeName.trim() : "";
      const contactName = typeof body.contactName === "string" ? body.contactName.trim() : "";
      const contactPhone = typeof body.contactPhone === "string" ? body.contactPhone.trim() : "";
      if (!storeName || storeName.length > 100 || contactName.length > 100 || contactPhone.length > 40) {
        return jsonResponse({ ok: false, error: "請填寫有效門市名稱；聯絡人最多 100 字、電話最多 40 字" }, 400);
      }
      const key = `store:${body.storeId}`;
      const raw = await env.ROUTES_KV.get(key);
      if (!raw) return jsonResponse({ ok: false, error: "找不到該分店資料" }, 404);
      let record;
      try { record = JSON.parse(raw); } catch (_) { return jsonResponse({ ok: false, error: "分店資料格式錯誤" }, 500); }
      record.storeName = storeName;
      record.contactName = contactName;
      record.contactPhone = contactPhone;
      await env.ROUTES_KV.put(key, JSON.stringify(record));
      await invalidateRouteCache(body.storeId);
      return jsonResponse({ ok: true, storeId: body.storeId });
    }

    if (url.pathname === "/api/delete-store" && request.method === "POST") {
      let body;
      try { body = await request.json(); } catch (_) { return jsonResponse({ ok: false, error: "JSON 格式錯誤" }, 400); }
      if (!isAdminSecret(body.secret)) return jsonResponse({ ok: false, error: "管理密碼錯誤或尚未設定管理密鑰" }, adminSecretConfigured ? 401 : 503);
      if (!validStoreId(body.storeId)) {
        return jsonResponse({ ok: false, error: "分店代號格式錯誤" }, 400);
      }
      const key = `store:${body.storeId}`;
      const existing = await env.ROUTES_KV.get(key);
      if (!existing) return jsonResponse({ ok: false, error: "找不到該分店資料" }, 404);
      let cursor;
      do {
        const page = await env.ROUTES_KV.list({ prefix: `module-code:${body.storeId}:`, ...(cursor ? { cursor } : {}) });
        for (const entry of page.keys || []) await env.ROUTES_KV.delete(entry.name);
        cursor = page.list_complete ? undefined : page.cursor;
      } while (cursor);
      await env.ROUTES_KV.delete(key);
      await invalidateRouteCache(body.storeId);
      return jsonResponse({ ok: true, storeId: body.storeId });
    }

    let storeId = url.searchParams.get("store");
    let forwardPath = url.pathname;
    if (!storeId) {
      const segs = url.pathname.split("/").filter(Boolean);
      const first = segs[0] || "";
      if (segs.length > 1 && validStoreId(first) && !["api", "hq"].includes(first.toLowerCase())) {
        const candidate = await getRouteRecord(first);
        if (candidate) {
          storeId = first;
          forwardPath = "/" + segs.slice(1).join("/");
        }
      }
      if (!storeId) storeId = "store01";
    }

    const raw = await getRouteRecord(storeId);
    if (!raw) {
      return new Response("門市尚未連線，請確認店內小助手已啟動。", {
        status: 503,
        headers: { "Content-Type": "text/plain; charset=utf-8" }
      });
    }

    const record = JSON.parse(raw);
    if (!record.enabled) {
      return new Response("本店目前暫停線上點餐服務。", {
        status: 403,
        headers: { "Content-Type": "text/plain; charset=utf-8" }
      });
    }

    const targetUrl = new URL(forwardPath + url.search, record.tunnelUrl);
    return Response.redirect(targetUrl.toString(), 302);
  }
};

const HQ_HTML = `<!doctype html>
<html lang="zh-Hant">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex,nofollow">
<title>OrangePOS｜總部多店總覽</title>
<style>
:root{color-scheme:light;--orange:#f28c28;--ink:#222;--muted:#68707a;--line:#e6e8eb;--green:#16834a;--red:#c73333;--bg:#f5f6f8}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);font-family:system-ui,-apple-system,"Noto Sans TC",sans-serif}
header{background:#fff;border-bottom:1px solid var(--line);padding:18px max(18px,calc((100% - 980px)/2));display:flex;align-items:center;justify-content:space-between;gap:12px}
h1{font-size:21px;margin:0}.wrap{max-width:980px;margin:24px auto;padding:0 16px}.panel{background:#fff;border:1px solid var(--line);border-radius:16px;padding:24px;box-shadow:0 5px 24px #151b2608}
#login{max-width:430px;margin:10vh auto}.hint{color:var(--muted);margin:8px 0 18px}label{font-weight:650;display:block;margin-bottom:8px}input{width:100%;border:1px solid #cfd4da;border-radius:10px;padding:12px;font:inherit;margin-bottom:12px}
button,.button{font:inherit;font-weight:650;border:0;border-radius:10px;padding:10px 14px;cursor:pointer;text-decoration:none;display:inline-flex;align-items:center;justify-content:center;gap:6px}
.primary{background:var(--orange);color:#fff}.secondary{background:#edf0f3;color:#252a30}.danger{background:#fff0f0;color:#a72222}.small{padding:8px 10px;font-size:14px}
#message{min-height:22px;color:var(--red);margin-top:10px}.toolbar{display:flex;justify-content:space-between;align-items:center;gap:12px;margin:0 0 16px}.sub{color:var(--muted);font-size:14px}.cards{display:grid;gap:14px}.card{background:#fff;border:1px solid var(--line);border-radius:14px;padding:18px;display:grid;grid-template-columns:minmax(0,1fr) auto;gap:14px;align-items:center}.card h2{font-size:18px;margin:0 0 6px}.meta{color:var(--muted);font-size:14px;line-height:1.7}.state{font-weight:750;white-space:nowrap}.online{color:var(--green)}.offline{color:var(--red)}.actions{display:flex;flex-wrap:wrap;justify-content:flex-end;gap:8px}.empty{padding:28px;text-align:center;color:var(--muted);border:1px dashed #ccd1d8;border-radius:12px}
.store-form{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px 14px}.store-form label{margin:0}.store-form input{margin:6px 0 0}.store-form .full{grid-column:1/-1}.store-form button{justify-self:start}.store-dialog{width:min(480px,calc(100% - 28px));border:0;border-radius:16px;padding:22px;box-shadow:0 20px 70px #1115}.store-dialog::backdrop{background:#1118}.store-dialog h2{margin:0 0 14px}.dialog-actions{display:flex;justify-content:flex-end;gap:8px;margin-top:8px}.module-admin{grid-column:1/-1;border-top:1px solid var(--line);padding-top:12px;margin-top:2px}.module-row{display:flex;align-items:center;justify-content:space-between;gap:10px;margin:8px 0;padding:9px 10px;background:#f8f9fa;border-radius:9px}.module-toggle{min-width:102px;border:1px solid transparent;border-radius:999px;font-weight:800}.module-toggle.approved{background:#e8f5ed;color:#176a3f;border-color:#b9dfc7}.module-toggle.unapproved{background:#fff5d9;color:#855900;border-color:#f0d98f}.module-toggle.disconnected{background:#fdeceb;color:#9e302c;border-color:#f1c1be}.module-toggle:disabled{cursor:not-allowed;opacity:.8}
@media(max-width:650px){header{padding:16px}.wrap{margin:16px auto}.panel{padding:18px}.card{grid-template-columns:1fr}.actions{justify-content:flex-start}.toolbar{align-items:flex-start}h1{font-size:19px}.store-form{grid-template-columns:1fr}.store-form .full{grid-column:auto}}
</style>
</head>
<body>
<header><h1>OrangePOS｜總部多店總覽</h1><span class="sub">分店狀態、三項模組與遠端接單</span></header>
<main class="wrap">
<section id="login" class="panel" hidden>
<h2 style="margin:0">管理者驗證</h2><p class="hint">請輸入總部管理密碼以查看分店狀態。</p>
<form id="loginForm"><label for="password">管理密碼</label><input id="password" type="password" autocomplete="current-password" required><button class="primary" type="submit">登入總覽</button></form>
<div id="message" role="status"></div>
</section>
<section id="dashboard" hidden>
<div class="toolbar"><div><strong>分店狀態</strong><div id="count" class="sub"></div></div><button id="refresh" class="secondary">🔄 重新整理</button></div>
<section class="panel" style="margin-bottom:16px">
<h2 style="margin:0 0 6px">新增分店</h2><p class="sub" style="margin:0 0 14px">先登錄店家資訊；分店啟動後會由心跳自動接上路由。</p>
<form id="addStoreForm" class="store-form">
<label>Store ID<input id="newStoreId" required pattern="[A-Za-z0-9_-]+" maxlength="80" placeholder="例如 store02"></label>
<label>門市名稱<input id="newStoreName" required maxlength="100" placeholder="例如：橘點門市"></label>
<label>聯絡人姓名<input id="newContactName" maxlength="100" placeholder="選填"></label>
<label>聯絡電話<input id="newContactPhone" type="tel" maxlength="40" placeholder="選填"></label>
<button class="primary full" type="submit">新增分店</button>
</form>
</section>
<div id="cards" class="cards"></div><div id="dashMessage" class="sub" style="margin-top:12px"></div>
</section>
<dialog id="storeInfoDialog" class="store-dialog">
<form id="storeInfoForm" class="store-form">
<h2 class="full">編輯店家資訊</h2><p id="editStoreIdLabel" class="sub full" style="margin:0"></p>
<input id="editStoreId" type="hidden">
<label class="full">門市名稱<input id="editStoreName" required maxlength="100"></label>
<label>聯絡人姓名<input id="editContactName" maxlength="100"></label>
<label>聯絡電話<input id="editContactPhone" type="tel" maxlength="40"></label>
<div class="dialog-actions full"><button id="cancelStoreEdit" class="secondary" type="button">取消</button><button class="primary" type="submit">儲存資訊</button></div>
</form>
</dialog>
</main>
<script>
(function(){
  var login=document.getElementById('login'), dashboard=document.getElementById('dashboard');
  var form=document.getElementById('loginForm'), password=document.getElementById('password');
  var message=document.getElementById('message'), dashMessage=document.getElementById('dashMessage');
  var cards=document.getElementById('cards'), count=document.getElementById('count');
  var addStoreForm=document.getElementById('addStoreForm'), storeInfoDialog=document.getElementById('storeInfoDialog'), storeInfoForm=document.getElementById('storeInfoForm');
  var editStoreId=document.getElementById('editStoreId'), editStoreName=document.getElementById('editStoreName'), editContactName=document.getElementById('editContactName'), editContactPhone=document.getElementById('editContactPhone');
  function setLoginError(text){login.hidden=false;dashboard.hidden=true;message.textContent=text||'';}
  function taipeiTime(value){if(!value)return '尚無心跳資料';var d=new Date(value);if(isNaN(d.getTime()))return '時間格式無效';return new Intl.DateTimeFormat('zh-TW',{timeZone:'Asia/Taipei',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false}).format(d);}
  function makeButton(text,cls,fn){var b=document.createElement('button');b.className=cls+' small';b.textContent=text;b.addEventListener('click',fn);return b;}
  function openStoreEditor(s){editStoreId.value=s.storeId;document.getElementById('editStoreIdLabel').textContent='Store ID：'+s.storeId;editStoreName.value=s.storeName||'';editContactName.value=s.contactName||'';editContactPhone.value=s.contactPhone||'';storeInfoDialog.showModal();}
  function render(stores,secret){cards.textContent='';count.textContent='共 '+stores.length+' 間分店';dashMessage.textContent='';if(!stores.length){var empty=document.createElement('div');empty.className='empty';empty.textContent='目前沒有已登錄的分店。';cards.appendChild(empty);return;}
    stores.forEach(function(s){var card=document.createElement('article');card.className='card';var info=document.createElement('div');var name=document.createElement('h2');name.textContent=s.storeName||s.storeId;info.appendChild(name);var detail=document.createElement('div');detail.className='meta';detail.textContent='Store ID：'+s.storeId+'　｜　聯絡人：'+(s.contactName||'未填寫')+'　｜　電話：'+(s.contactPhone||'未填寫')+'　｜　最後心跳（台北時間）：'+taipeiTime(s.updatedAt);info.appendChild(detail);
      var state=document.createElement('div');var age=s.updatedAt?Date.now()-new Date(s.updatedAt).getTime():Infinity;var online=Number.isFinite(age)&&age<=3900000;state.className='state '+(online?'online':'offline');var connection=online?'🟢 連線中':(!s.updatedAt?'🔴 尚未連線':'🔴 離線（心跳超過 65 分鐘）');state.textContent=connection+'　｜　掃碼 '+(s.enabled?'開啟':'停用');
      var modules=document.createElement('section');modules.className='module-admin';var moduleTitle=document.createElement('strong');moduleTitle.textContent='模組狀態與總部開關';modules.appendChild(moduleTitle);var moduleLabels={dual:'雙機連線與共享資料夾',invoice:'電子發票設定',delivery:'外送平台自動接單'};Object.keys(moduleLabels).forEach(function(module){var status=s.modules&&s.modules[module]||{};var released=status.released===true;var row=document.createElement('div');row.className='module-row';var label=document.createElement('strong');label.textContent=moduleLabels[module];var tone=!online?'disconnected':released?'approved':'unapproved';var caption=!online?'🔴 斷線':released?'🟢 通行':'🟡 未開啟';var toggleButton=makeButton(caption,'module-toggle '+tone,async function(){if(!online||toggleButton.disabled)return;var enabled=!released;toggleButton.disabled=true;toggleButton.textContent='⏳ 更新中';try{var r=await fetch('/api/module-release',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({secret:secret,storeId:s.storeId,module:module,enabled:enabled}),cache:'no-store'});var d=await r.json();if(!r.ok||!d.ok||d.module!==module||d.released!==enabled)throw new Error(d.error||'更新失敗');await load(secret);dashMessage.textContent=s.storeId+'・'+moduleLabels[module]+(enabled?'已放行。':'已關閉。');}catch(e){dashMessage.textContent='模組狀態更新失敗：'+e.message;toggleButton.disabled=!online;toggleButton.textContent=caption;}});toggleButton.disabled=!online;toggleButton.title=!online?'分店離線或心跳逾時':(released?'點擊關閉此分店模組':'點擊放行此分店模組');toggleButton.setAttribute('aria-label',moduleLabels[module]+'：'+caption);row.append(label,toggleButton);modules.appendChild(row);});info.appendChild(modules);
      var right=document.createElement('div');right.appendChild(state);var actions=document.createElement('div');actions.className='actions';actions.appendChild(makeButton('編輯店家資訊','secondary',function(){openStoreEditor(s);}));var link=document.createElement('a');link.className='button secondary small';link.href='/'+encodeURIComponent(s.storeId)+'/hq-orangepos';link.textContent='進入分店管理';actions.appendChild(link);
      var toggleButton=makeButton(s.enabled?'停用掃碼':'開啟掃碼','secondary',async function(){try{dashMessage.textContent='正在更新 '+s.storeId+'…';var r=await fetch('/api/toggle',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({secret:secret,storeId:s.storeId,enabled:!s.enabled}),cache:'no-store'});var d=await r.json();if(!r.ok||!d.ok)throw new Error(d.error||'更新失敗');await load(secret);}catch(e){dashMessage.textContent='掃碼開關更新失敗：'+e.message;}});if(!s.hasTunnelUrl&&!s.enabled){toggleButton.disabled=true;toggleButton.title='分店首次心跳連線後才能設定掃碼開關';}actions.appendChild(toggleButton);
      actions.appendChild(makeButton('刪除分店','danger',async function(){if(!window.confirm('確定刪除分店 '+s.storeId+' 的路由資料？'))return;try{dashMessage.textContent='正在刪除 '+s.storeId+'…';var r=await fetch('/api/delete-store',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({secret:secret,storeId:s.storeId}),cache:'no-store'});var d=await r.json();if(!r.ok||!d.ok)throw new Error(d.error||'刪除失敗');await load(secret);}catch(e){dashMessage.textContent='刪除失敗：'+e.message;}}));right.appendChild(actions);card.appendChild(info);card.appendChild(right);cards.appendChild(card);
    });
  }
  async function load(secret){login.hidden=true;dashboard.hidden=false;dashMessage.textContent='正在載入分店資料…';try{var r=await fetch('/hq',{method:'GET',headers:{'Authorization':'Bearer '+secret,'Accept':'application/json'},cache:'no-store'});var d=await r.json();if(!r.ok||!d.ok)throw new Error(d.error||'驗證失敗');sessionStorage.setItem('orangePOSAdminSecret',secret);render(d.stores||[],secret);}catch(e){sessionStorage.removeItem('orangePOSAdminSecret');setLoginError(e.message||'無法讀取總覽，請重新登入。');}}
  addStoreForm.addEventListener('submit',async function(e){e.preventDefault();var secret=sessionStorage.getItem('orangePOSAdminSecret');var payload={secret:secret,storeId:document.getElementById('newStoreId').value.trim(),storeName:document.getElementById('newStoreName').value.trim(),contactName:document.getElementById('newContactName').value.trim(),contactPhone:document.getElementById('newContactPhone').value.trim()};try{dashMessage.textContent='正在新增分店…';var r=await fetch('/api/add-store',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload),cache:'no-store'});var d=await r.json();if(!r.ok||!d.ok)throw new Error(d.error||'新增失敗');addStoreForm.reset();await load(secret);dashMessage.textContent='分店 '+payload.storeId+' 已新增；店內小助手連線後會自動接上路由。';}catch(err){dashMessage.textContent='新增分店失敗：'+err.message;}});
  storeInfoForm.addEventListener('submit',async function(e){e.preventDefault();var secret=sessionStorage.getItem('orangePOSAdminSecret');var payload={secret:secret,storeId:editStoreId.value,storeName:editStoreName.value.trim(),contactName:editContactName.value.trim(),contactPhone:editContactPhone.value.trim()};try{var r=await fetch('/api/update-store-info',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload),cache:'no-store'});var d=await r.json();if(!r.ok||!d.ok)throw new Error(d.error||'儲存失敗');storeInfoDialog.close();await load(secret);dashMessage.textContent='已更新 '+payload.storeId+' 的店家資訊。';}catch(err){dashMessage.textContent='店家資訊儲存失敗：'+err.message;}});
  document.getElementById('cancelStoreEdit').addEventListener('click',function(){storeInfoDialog.close();});
  form.addEventListener('submit',function(e){e.preventDefault();var value=password.value.trim();if(!value){setLoginError('請輸入管理密碼。');return;}load(value);});
  document.getElementById('refresh').addEventListener('click',function(){var s=sessionStorage.getItem('orangePOSAdminSecret');if(s)load(s);else setLoginError('登入狀態已逾時，請重新登入。');});
  var saved=sessionStorage.getItem('orangePOSAdminSecret');if(saved)load(saved);else setLoginError('');
})();
</script>
</body>
</html>`;
