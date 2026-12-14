import { AppRegistry } from "react-native";

AppRegistry.registerHeadlessTask(
  "OrangePOSBackgroundReprint",
  () => require("./lib/orangepos/background-reprint").runBackgroundReprint,
);

require("expo-router/entry");
