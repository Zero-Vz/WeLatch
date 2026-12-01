import { exec, toast } from "./kernelsu.js";

const CONFIG = "/data/adb/modules/welatch/config.sh";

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

export function setStyle(style) {
  return shell(`${CONFIG} style ${style}`);
}

export function getStatus() {
  return shell(`${CONFIG} status`);
}

export function restartHost() {
  return shell(`${CONFIG} restart`);
}

export function getDiagnostics() {
  return shell(`${CONFIG} diag`);
}

export { toast };
