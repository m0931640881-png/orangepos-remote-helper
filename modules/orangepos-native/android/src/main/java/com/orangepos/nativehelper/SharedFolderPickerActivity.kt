package com.orangepos.nativehelper

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile

/** Isolated SAF picker activity; persisted access is limited to the selected directory tree. */
class SharedFolderPickerActivity : Activity() {
  companion object {
    private const val REQUEST_TREE = 27418
    const val EXTRA_USB_BACKUP = "com.orangepos.nativehelper.PICK_USB_BACKUP_FOLDER"
  }
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (savedInstanceState != null) return
    val usbBackup = intent.getBooleanExtra(EXTRA_USB_BACKUP, false)
    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val initialUri = if (usbBackup) UsbBackupRestore.folderUri(this@SharedFolderPickerActivity)
          else Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FOrangePOS")
        initialUri?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
      }
    }
    try { startActivityForResult(intent, REQUEST_TREE) } catch (_: Exception) { finish() }
  }
  @Deprecated("SAF picker callback")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == REQUEST_TREE && resultCode == Activity.RESULT_OK) {
      val tree = data?.data
      if (tree != null && tree.scheme == "content" && DocumentFile.fromTreeUri(this, tree)?.isDirectory == true) {
        try {
          val flags = (data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
          contentResolver.takePersistableUriPermission(tree, flags)
          if (intent.getBooleanExtra(EXTRA_USB_BACKUP, false)) UsbBackupRestore.saveFolderUri(applicationContext, tree)
          else SafSync.saveFolderUri(applicationContext, tree)
        } catch (_: SecurityException) { /* Picker grant may be transient on an unusual provider. */ }
      }
    }
    finish()
  }

}
