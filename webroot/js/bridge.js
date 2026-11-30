import { exec, toast } from "./kernelsu.js";

const CONFIG = "/data/adb/modules/recall_guard/config.sh";

export function hasShellBridge() {
  return typeof window.ksu?.exec === "function";
}

export async function shell(command) {
  const result = await exec(command);
  if (result.errno !== 0) {
    throw new Error(result.stderr || `shell failed (${result.errno})`);
  }
  return result.stdout;
}

export function getConfig() {
  return shell(`${CONFIG} get`);
}

export function setEnabled(enabled) {
  return shell(`${CONFIG} set ${enabled ? 1 : 0}`);
}

export function getStatus() {
  return shell(`${CONFIG} status`);
}

export function restartHost() {
  return shell(`${CONFIG} target | xargs -I{} sh -c 'am force-stop {}; am start -n {}/com.tencent.mm.ui.LauncherUI'`);
}

export { toast };
