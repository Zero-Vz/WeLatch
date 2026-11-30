let rgCallbackCounter = 0;

function rgCallbackName(prefix) {
  return `${prefix}_rg_${Date.now()}_${rgCallbackCounter++}`;
}

export function exec(command, options = {}) {
  return new Promise((resolve, reject) => {
    const name = rgCallbackName("exec");
    window[name] = (errno, stdout, stderr) => {
      resolve({ errno, stdout: stdout || "", stderr: stderr || "" });
      delete window[name];
    };
    try {
      if (typeof globalThis.ksu?.exec !== "function") {
        throw new Error("ksu.exec is not available");
      }
      globalThis.ksu.exec(command, JSON.stringify(options), name);
    } catch (error) {
      delete window[name];
      reject(error);
    }
  });
}

export function toast(message) {
  if (typeof globalThis.ksu?.toast === "function") globalThis.ksu.toast(message);
}
