import { getConfig, setEnabled, setStyle, getStatus, restartHost, getDiagnostics, toast, hasShellBridge } from "./bridge.js";

const switchEl = document.getElementById("anti-recall-switch");
const configEl = document.getElementById("config-value");
const statusEl = document.getElementById("status-output");
const stateEl = document.getElementById("module-state");
const toastEl = document.getElementById("toast");

function showToast(message) {
  toastEl.textContent = message;
  toastEl.classList.add("show");
  toast(message);
  setTimeout(() => toastEl.classList.remove("show"), 2200);
}

function parseConfig(text) {
  const out = {};
  for (const line of text.split("\n")) {
    const [key, value] = line.split("=");
    if (key && value !== undefined) out[key.trim()] = value.trim();
  }
  return out;
}

async function refresh() {
  if (!hasShellBridge()) {
    stateEl.textContent = "无 Shell 桥";
    statusEl.textContent = "当前环境没有 ksu.exec，请在 KernelSU / APatch WebUI 中打开本页。";
    return;
  }
  try {
    const cfg = parseConfig(await getConfig());
    switchEl.checked = cfg.anti_recall === "1";
    configEl.textContent = `target=${cfg.target || "com.tencent.mm"}  anti_recall=${cfg.anti_recall || "?"}  style=${cfg.recall_style || "dim"}`;
    const style = cfg.recall_style || "dim";
    const styleRadio = document.querySelector(`input[name="recall-style"][value="${style}"]`);
    if (styleRadio) styleRadio.checked = true;
    statusEl.textContent = await getStatus();
    stateEl.textContent = switchEl.checked ? "已开启" : "已关闭";
  } catch (error) {
    stateEl.textContent = "读取失败";
    statusEl.textContent = String(error);
  }
}

switchEl.addEventListener("change", async () => {
  const next = switchEl.checked;
  try {
    await setEnabled(next);
    stateEl.textContent = next ? "已开启" : "已关闭";
    showToast(next ? "防撤回已开启" : "防撤回已关闭");
    await refresh();
  } catch (error) {
    switchEl.checked = !next;
    showToast(`保存失败: ${error}`);
  }
});

for (const radio of document.querySelectorAll('input[name="recall-style"]')) {
  radio.addEventListener("change", async () => {
    if (!radio.checked) return;
    const value = radio.value;
    try {
      await setStyle(value);
      showToast(`显示样式已设为：${radio.parentElement.querySelector("strong").textContent}`);
      await refresh();
    } catch (error) {
      showToast(`保存失败: ${error}`);
      await refresh();
    }
  });
}

document.getElementById("btn-refresh").addEventListener("click", refresh);
document.getElementById("btn-restart").addEventListener("click", async () => {
  try {
    await restartHost();
    showToast("已发送重启命令，微信稍后重新打开");
  } catch (error) {
    showToast(`重启失败: ${error}`);
  }
});

document.getElementById("btn-diag").addEventListener("click", async () => {
  const out = document.getElementById("diag-output");
  out.hidden = false;
  out.textContent = "读取中...";
  try {
    out.textContent = await getDiagnostics();
  } catch (error) {
    out.textContent = `读取失败: ${error}`;
  }
});

refresh();
