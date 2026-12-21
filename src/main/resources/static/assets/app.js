/* AIOps Copilot 前端控制器
 *
 * 四种模式共用一套"会话 + 消息"结构：
 *   rag  — 知识库问答（默认快通道，聊天内可切换深度推理）
 *   chat — 自由对话（默认快通道）
 *   ops  — 运维问答（qwen + Prometheus/健康工具，模型自主取数）
 *   cs   — 智能客服（快通道 + 知识库检索 + 客服口吻 + 未命中转人工建议）
 *
 * 关键设计：
 * - 会话与消息以服务端为准，前端不做本地持久化（手机和电脑看到同一份）；
 * - 生成由服务端后台推进，这里只订阅 SSE 快照，断开/重连都不会中断生成；
 * - 快照是"完整正文"，渲染整体覆盖，不做增量拼接，天然免疫丢包与乱序；
 * - 朗读使用 Web Speech 的本地音色。
 */

import { api, ApiError, getToken, setToken, streamUrl, assetStreamUrl } from "./api.js";
import { renderMarkdown, escapeHtml } from "./markdown.js";
import { createLocalSpeechTts } from "./tts.js";

const SETTINGS_KEY = "aiops.chat.settings.v1";
const SIDEBAR_COLLAPSED_KEY = "aiops.chat.sidebarCollapsed.v1";
const ASSISTANT_MODES = ["ops", "rag", "cs", "chat"];
const ASSISTANT_MODE_LABELS = { ops: "运维问答", rag: "知识库问答", cs: "智能客服", chat: "自由对话" };
const emptyAvatarMap = () => ({ ops: "", rag: "", cs: "", chat: "" });
function normalizeAvatarMap(value, fallback = "") {
  const source = value && typeof value === "object" ? value : {};
  const result = emptyAvatarMap();
  for (const mode of ASSISTANT_MODES) {
    result[mode] = typeof source[mode] === "string" ? source[mode] : fallback;
  }
  return result;
}
const DEFAULTS = {
  ttsEnabled: true,
  autoRead: true,
  voiceURI: "",
  rate: 1,
  pitch: 1,
  prosody: true,
  engineFallback: false,
  showReasoning: true,
  assistantAvatars: emptyAvatarMap(), // 各模式服务端头像的本地缓存（data URL）
  assistantAvatarVersions: emptyAvatarMap(), // 各模式已同步到的服务端版本；空 = 还没同步过
};

const $ = (selector, root = document) => root.querySelector(selector);
const $$ = (selector, root = document) => Array.from(root.querySelectorAll(selector));
const customSelectControls = new WeakMap();
let openCustomSelect = null;

const state = {
  conversations: [],
  conversationsError: null,
  conversationQuery: "",
  conversationGroupsInitialized: false,
  collapsedConversationModes: new Set(),
  expandedConversationModes: new Set(),
  // 删除会话时保留该分类删除前的排序时间，避免分类因为“最近一条被删”而掉到最后
  conversationModeOrderFloors: new Map(),
  conversation: null,
  viewingHome: true,
  viewingDashboard: false,
  // OPS 会话内的能力面板：实时问答（chat）或深度诊断（diagnosis）
  opsPane: "chat",
  dashboardData: null,
  dashboardError: null,
  dashboardTarget: "",
  dashboardRequestSeq: 0,
  dashboardLoading: false,
  dashboardHealthData: null,
  lastDashboardHealthAt: 0,
  diagnosisTasks: [],
  diagnosisError: null,
  diagnosisLoadFailed: false,
  diagnosisLoaded: false,
  diagnosisLoading: false,
  diagnosisSubmitting: false,
  diagnosisRequestSeq: 0,
  streamingId: null,
  eventSource: null,
  streamErrors: 0,
  sending: false,
  stopping: false,
  deepUpdating: false,
  creatingConversation: false,
  readIds: new Set(),
  startedTts: new Set(),
  noAutoRead: new Set(),
  openReasoning: new Set(),
  messageEls: new Map(),
  stickToBottom: true,
  lastScrollTop: 0,
  lastTouchY: null,
  lastConversationStamp: "",
};


// 各模式助手头像：服务端返回的 blob URL 是跨设备同步后的显示源；本地 data URL 只做离线缓存。
const assistantAvatarObjectUrls = new Map();
let assistantAvatarSyncPromise = null;
// 资产失效流：助手头像版本变化通过 SSE 推送，取代定时轮询。
let assetEventSource = null;
let assetStreamEverConnected = false;
let assetStreamLastRevision = 0;

let settings = loadSettings();
setToken(settings.token || "");

const tts = createLocalSpeechTts({
  getSettings: () => ({ ...settings }),
  onStateChange: () => {
    refreshReadButtons();
    updateTtsButton();
  },
  onUnavailable: (reason) => {
    const messages = {
      unsupported: "当前浏览器不支持本地朗读",
      muted: "朗读已关闭，可在设置里开启",
      noLocalVoice: "没有找到设备自带音色，可在设置里开启“系统默认朗读”",
      engineError: "朗读出错了，已停止本条朗读",
      stalled: "朗读没有响应，已停止本条朗读",
    };
    feedback(messages[reason] || "朗读不可用", "error");
  },
  // tts.js 创建时会同步触发一次 onVoicesChange（refreshVoices），此时 const tts 尚未赋值，
  // 直接调 renderVoiceOptions() 会因访问 tts.localVoices() 抛 TDZ，打断 init()。
  // 推到微任务里等赋值完成再渲染。
  onVoicesChange: () => queueMicrotask(() => renderVoiceOptions()),
});

init();

async function init() {
  // 桌面侧栏折叠状态先于首帧铺上，避免打开页面后再跳一下宽度；手机端只保留抽屉，不沿用折叠类。
  if (isDesktopSidebarViewport() && readSidebarCollapsedPreference()) document.body.classList.add("sidebar-collapsed");
  syncSidebarForViewport();
  bindEvents();
  initCustomSelects();
  setupViewport();
  syncSettingsForm();
  updateTtsButton();
  registerServiceWorker();
  renderHome();
  refreshDashboardTeaser();
  renderVoiceOptions();
  updateVoiceStatus();
  await Promise.allSettled([loadConversations(), loadAssistantAvatars()]);
  startAssetStream();
  // 会话/消息按空闲 10 秒对账；助手头像同步由 SSE 事件推送，不在这里轮询
  setInterval(syncTick, 10000);
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible") {
      ensureAssetStream();
      syncTick();
    }
  });
}

// ---------------------------------------------------------------- 设置

function loadSettings() {
  try {
    const raw = JSON.parse(localStorage.getItem(SETTINGS_KEY) || "{}");
    const merged = { ...DEFAULTS, ...raw, token: getToken() };
    // 旧版是“四种模式共用一个助手头像”：升级后把它作为四个模式的初始缓存，首次连接时自动上传迁移到服务端。
    const legacyAvatar = typeof raw.assistantAvatar === "string" ? raw.assistantAvatar : "";
    const legacyVersion = typeof raw.assistantAvatarVersion === "string" ? raw.assistantAvatarVersion : "";
    merged.assistantAvatars = normalizeAvatarMap(raw.assistantAvatars, legacyAvatar);
    merged.assistantAvatarVersions = normalizeAvatarMap(raw.assistantAvatarVersions, legacyVersion);
    delete merged.assistantAvatar;
    delete merged.assistantAvatarVersion;
    return merged;
  } catch {
    return { ...DEFAULTS, token: getToken(), assistantAvatars: emptyAvatarMap(), assistantAvatarVersions: emptyAvatarMap() };
  }
}

function persistSettings() {
  const { token, ...rest } = settings;
  try { localStorage.setItem(SETTINGS_KEY, JSON.stringify(rest)); } catch { /* 隐私模式忽略 */ }
}

// ---------------------------------------------------------------- 设置
function syncSettingsForm() {
  $("#set-token").value = getToken();
  $("#set-tts-enabled").checked = settings.ttsEnabled;
  $("#set-auto-read").checked = settings.autoRead;
  $("#set-rate").value = String(settings.rate);
  $("#set-pitch").value = String(settings.pitch);
  $("#set-prosody").checked = settings.prosody;
  $("#set-fallback").checked = settings.engineFallback;
  $("#set-reasoning").checked = settings.showReasoning;
  $("#out-rate").textContent = Number(settings.rate).toFixed(1);
  $("#out-pitch").textContent = Number(settings.pitch).toFixed(1);
  for (const mode of ASSISTANT_MODES) syncAssistantAvatarPreview(mode);
}

function assistantAvatarSrc(mode) {
  return assistantAvatarObjectUrls.get(mode) || settings.assistantAvatars?.[mode] || "";
}

function syncAssistantAvatarPreview(mode) {
  const el = document.getElementById(`assistant-avatar-preview-${mode}`);
  if (!el) return;
  const src = assistantAvatarSrc(mode);
  if (src) {
    el.style.backgroundImage = `url("${src}")`;
    el.classList.add("has-image");
    el.textContent = "";
  } else {
    el.style.backgroundImage = "";
    el.classList.remove("has-image");
    el.textContent = assistantName(mode).trim().slice(0, 1);
  }
}

function refreshAssistantAvatarForMode(mode) {
  syncAssistantAvatarPreview(mode);
  if (state.conversation && isChatView() && !state.streamingId
      && state.conversation.mode === mode) {
    renderMessages(false);
  }
}

/** 只有聊天会话属于“对话视图”；工作台首页与实时看板算非聊天视图 */
function isChatView() {
  return !state.viewingHome && !state.viewingDashboard;
}

/** 当前是否处于 OPS 运维问答会话（实时问答与深度诊断共用该能力域） */
function isOpsConversation() {
  return isChatView() && Boolean(state.conversation) && state.conversation.mode === "ops";
}

/** 运维问答内是否切换到“深度诊断”子面板 */
function isOpsDiagnosisPane() {
  return isOpsConversation() && state.opsPane === "diagnosis";
}

/** 同步运维问答顶部能力切换条与两个子面板的显隐 */
function syncOpsWorkspacePane() {
  const active = isOpsDiagnosisPane();
  const shell = $("#view-chat .chat-shell");
  if (shell) shell.classList.toggle("diagnosis-active", active);
  const bar = $("#ops-mode-bar");
  if (bar) bar.hidden = !isOpsConversation();
  const pane = $("#ops-diagnosis-pane");
  if (pane) pane.hidden = !active;
  const chatTab = $("#ops-mode-chat");
  if (chatTab) {
    chatTab.classList.toggle("is-active", !active);
    chatTab.setAttribute("aria-selected", String(!active));
  }
  const diagnosisTab = $("#ops-mode-diagnosis");
  if (diagnosisTab) {
    diagnosisTab.classList.toggle("is-active", active);
    diagnosisTab.setAttribute("aria-selected", String(active));
  }
}

/** 替换某模式的服务端 blob URL；revoke 旧地址，避免切换头像后把内存一直占着 */
function setAssistantAvatarObjectUrl(mode, url) {
  const previous = assistantAvatarObjectUrls.get(mode);
  if (previous) URL.revokeObjectURL(previous);
  if (url) assistantAvatarObjectUrls.set(mode, url);
  else assistantAvatarObjectUrls.delete(mode);
  refreshAssistantAvatarForMode(mode);
}

function blobToDataUrl(blob) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result || ""));
    reader.onerror = () => reject(reader.error || new Error("头像缓存失败"));
    reader.readAsDataURL(blob);
  });
}

function dataUrlToFile(dataUrl, name) {
  const match = String(dataUrl || "").match(/^data:([^;]+);base64,(.*)$/);
  if (!match) throw new Error("头像数据格式不正确");
  const binary = atob(match[2]);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
  return new File([bytes], name, { type: match[1] });
}

function uploadAssistantAvatarDataUrl(mode, dataUrl) {
  return api.uploadAssistantAvatar(mode, dataUrlToFile(dataUrl, `assistant-${mode}-avatar.png`));
}

/**
 * 各模式助手头像以服务端为准，跨设备同步：
 * - 服务端有头像：下载为 blob URL 显示，同时缓存 data URL 供离线/首屏使用；
 * - 服务端为空、本地有旧版头像：自动上传一次做迁移；
 * - 服务端版本号消失（别的设备点了“恢复默认”）：清掉对应模式的本地缓存，避免旧头像复活。
 * 版本只在启动、设置保存、SSE 重连时查一次；运行中由资产事件流推送，不再做定时轮询。
 */
async function loadAssistantAvatars() {
  if (assistantAvatarSyncPromise) return assistantAvatarSyncPromise;
  assistantAvatarSyncPromise = syncAssistantAvatarsFromServer().finally(() => {
    assistantAvatarSyncPromise = null;
  });
  return assistantAvatarSyncPromise;
}

async function syncAssistantAvatarsFromServer() {
  let meta;
  try {
    meta = await api.assistantAvatarsMeta();
  } catch {
    // 401 / 网络异常：继续使用本地缓存，不打断页面
    return;
  }
  const versions = meta?.versions && typeof meta.versions === "object" ? meta.versions : {};
  for (const mode of ASSISTANT_MODES) {
    const serverVersion = String(versions[mode] || "");
    if (serverVersion) {
      try {
        await applyAssistantAvatarVersion(mode, serverVersion);
      } catch {
        // 单张头像下载失败保留本地缓存，下次重连再对账
      }
      continue;
    }
    if (settings.assistantAvatarVersions[mode]) {
      clearAssistantAvatarLocal(mode);
      continue;
    }
    const localAvatar = settings.assistantAvatars[mode];
    if (localAvatar) {
      // 旧版只存在本机的头像：首次连上服务时迁移一次到该模式的服务端资产层；
      // 服务端已有版本时上面的分支会优先同步，不会被旧本地图覆盖。
      try {
        const uploadedVersion = await uploadAssistantAvatarDataUrl(mode, localAvatar);
        if (uploadedVersion) {
          settings.assistantAvatarVersions[mode] = String(uploadedVersion);
          persistSettings();
        }
      } catch {
        // 令牌未填或网络暂不可用：保留本地头像，下一次启动/重连再试
      }
    }
  }
}

/** 按版本刷新某模式头像；SSE 事件和启动对账共用同一条路径。 */
async function applyAssistantAvatarVersion(mode, version) {
  const nextVersion = String(version || "");
  if (!nextVersion || !ASSISTANT_MODES.includes(mode)) return;
  if (nextVersion === settings.assistantAvatarVersions[mode]
      && (assistantAvatarObjectUrls.has(mode) || settings.assistantAvatars[mode])) {
    return;
  }
  const blob = await api.assistantAvatarBlob(mode, nextVersion);
  let cache = "";
  try { cache = await blobToDataUrl(blob); } catch { /* 缓存失败不阻塞显示 */ }
  settings.assistantAvatarVersions[mode] = nextVersion;
  settings.assistantAvatars[mode] = cache;
  persistSettings();
  setAssistantAvatarObjectUrl(mode, URL.createObjectURL(blob));
}

function clearAssistantAvatarLocal(mode) {
  settings.assistantAvatarVersions[mode] = "";
  settings.assistantAvatars[mode] = "";
  persistSettings();
  setAssistantAvatarObjectUrl(mode, "");
}

function handleAssistantAvatarDeleted(mode) {
  if (!settings.assistantAvatarVersions[mode] && !settings.assistantAvatars[mode]
      && !assistantAvatarObjectUrls.has(mode)) return;
  clearAssistantAvatarLocal(mode);
}

function clearAssistantAvatar(mode) {
  if (!ASSISTANT_MODES.includes(mode)) return;
  const label = ASSISTANT_MODE_LABELS[mode] || "助手";
  const previousAvatar = settings.assistantAvatars[mode];
  const previousVersion = settings.assistantAvatarVersions[mode];
  settings.assistantAvatars[mode] = "";
  settings.assistantAvatarVersions[mode] = "";
  persistSettings();
  setAssistantAvatarObjectUrl(mode, "");
  feedback(`${label}头像已恢复默认`);
  api.deleteAssistantAvatar(mode).catch((error) => {
    settings.assistantAvatars[mode] = previousAvatar;
    settings.assistantAvatarVersions[mode] = previousVersion;
    persistSettings();
    refreshAssistantAvatarForMode(mode);
    feedback("清除失败，头像已恢复：" + (error.message || "请稍后重试"), "error");
  });
}

function readSettingsForm() {
  settings = {
    ...settings,
    token: $("#set-token").value.trim(),
    ttsEnabled: $("#set-tts-enabled").checked,
    autoRead: $("#set-auto-read").checked,
    voiceURI: $("#set-voice").value,
    rate: Number($("#set-rate").value) || 1,
    pitch: Number($("#set-pitch").value) || 1,
    prosody: $("#set-prosody").checked,
    engineFallback: $("#set-fallback").checked,
    showReasoning: $("#set-reasoning").checked,
  };
  persistSettings();
  setToken(settings.token);
}

function renderVoiceOptions() {
  const select = $("#set-voice");
  if (!select) return;
  const voices = tts.localVoices();
  const current = settings.voiceURI;
  select.innerHTML = "";
  const auto = document.createElement("option");
  auto.value = "";
  auto.textContent = "自动选择中文本地音色";
  select.append(auto);
  for (const voice of voices) {
    const option = document.createElement("option");
    option.value = voice.voiceURI;
    option.textContent = `${voice.name}（${voice.lang || "未知语言"}）`;
    select.append(option);
  }
  select.value = voices.some((voice) => voice.voiceURI === current) ? current : "";
  refreshCustomSelect(select);
  updateVoiceStatus();
}

// ---------------------------------------------------------------- 自定义下拉

/** 把页面里的原生 select 统一增强成可控样式的下拉，原生 select 仍作为值与事件的唯一来源 */
function initCustomSelects() {
  $$("select").forEach((select) => {
    refreshCustomSelect(select);
  });
}

function buildCustomSelect(select) {
  if (customSelectControls.has(select)) return customSelectControls.get(select);
  if (!select.id) select.id = `custom-select-${Math.random().toString(36).slice(2, 10)}`;

  const wrapper = document.createElement("div");
  wrapper.className = "select-control";
  const trigger = document.createElement("button");
  trigger.type = "button";
  trigger.className = "select-trigger";
  trigger.setAttribute("aria-haspopup", "listbox");
  trigger.setAttribute("aria-expanded", "false");
  const valueEl = document.createElement("span");
  valueEl.className = "select-value";
  const chevron = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  chevron.setAttribute("viewBox", "0 0 20 20");
  chevron.setAttribute("aria-hidden", "true");
  chevron.classList.add("select-chevron");
  chevron.innerHTML = `<path d="M5.5 7.5 10 12l4.5-4.5" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/>`;
  trigger.append(valueEl, chevron);

  const menu = document.createElement("div");
  menu.className = "select-menu";
  menu.id = `${select.id}-menu`;
  menu.setAttribute("role", "listbox");
  menu.hidden = true;
  trigger.setAttribute("aria-controls", menu.id);

  const label = $$("label").find((item) => item.htmlFor === select.id);
  if (label) {
    trigger.setAttribute("aria-label", label.textContent.trim());
    label.addEventListener("click", (event) => {
      event.preventDefault();
      trigger.focus();
    });
  }

  select.classList.add("select-native");
  select.hidden = true;
  select.setAttribute("aria-hidden", "true");
  select.tabIndex = -1;
  select.after(wrapper);
  wrapper.append(trigger, menu);

  const control = { select, trigger, menu, valueEl, activeIndex: -1 };
  customSelectControls.set(select, control);

  trigger.addEventListener("click", () => {
    if (select.disabled) return;
    if (menu.hidden) openCustomSelectMenu(control);
    else closeCustomSelectMenu(control);
  });
  trigger.addEventListener("keydown", (event) => handleCustomSelectKey(control, event));
  menu.addEventListener("click", (event) => {
    const option = event.target instanceof Element ? event.target.closest(".select-option") : null;
    if (!option) return;
    const index = Number(option.dataset.index);
    if (Number.isInteger(index)) chooseCustomSelectOption(control, index);
  });
  document.addEventListener("click", (event) => {
    if (!menu.hidden && event.target instanceof Node && !wrapper.contains(event.target)) {
      closeCustomSelectMenu(control);
    }
  });
  return control;
}

function refreshCustomSelect(select) {
  const control = buildCustomSelect(select);
  const options = Array.from(select.options);
  const selected = options[select.selectedIndex] || options.find((option) => option.value === select.value) || null;
  control.valueEl.textContent = selected ? selected.textContent : "请选择";
  control.valueEl.classList.toggle("is-placeholder", !selected);
  control.trigger.title = selected ? selected.textContent : "";
  control.trigger.disabled = select.disabled;
  control.menu.innerHTML = "";
  control.menu.setAttribute("aria-label", control.trigger.getAttribute("aria-label") || "选项列表");
  options.forEach((option, index) => {
    const item = document.createElement("button");
    item.type = "button";
    item.className = "select-option";
    item.id = `${select.id}-option-${index}`;
    item.dataset.index = String(index);
    item.setAttribute("role", "option");
    item.setAttribute("aria-selected", String(option.value === select.value));
    item.textContent = option.textContent;
    control.menu.append(item);
  });
  closeCustomSelectMenu(control);
}

function openCustomSelectMenu(control) {
  const options = $$(".select-option", control.menu);
  if (!options.length) return;
  if (openCustomSelect && openCustomSelect !== control) closeCustomSelectMenu(openCustomSelect);
  openCustomSelect = control;
  control.menu.hidden = false;
  control.trigger.setAttribute("aria-expanded", "true");
  const selectedIndex = control.select.selectedIndex;
  setCustomSelectActive(control, selectedIndex >= 0 && selectedIndex < options.length ? selectedIndex : 0);
}

function closeCustomSelectMenu(control) {
  control.menu.hidden = true;
  control.trigger.setAttribute("aria-expanded", "false");
  control.trigger.removeAttribute("aria-activedescendant");
  control.activeIndex = -1;
  $$(".select-option.is-active", control.menu).forEach((item) => item.classList.remove("is-active"));
  if (openCustomSelect === control) openCustomSelect = null;
}

function setCustomSelectActive(control, index) {
  const options = $$(".select-option", control.menu);
  if (!options.length) return;
  const next = Math.max(0, Math.min(options.length - 1, index));
  options.forEach((option, i) => option.classList.toggle("is-active", i === next));
  control.activeIndex = next;
  control.trigger.setAttribute("aria-activedescendant", options[next].id);
  options[next].scrollIntoView({ block: "nearest" });
}

function chooseCustomSelectOption(control, index) {
  const option = control.select.options[index];
  if (!option) return;
  const changed = control.select.value !== option.value;
  control.select.value = option.value;
  if (changed) control.select.dispatchEvent(new Event("change", { bubbles: true }));
  control.valueEl.textContent = option.textContent;
  control.valueEl.classList.remove("is-placeholder");
  control.trigger.title = option.textContent;
  $$(".select-option", control.menu).forEach((item, i) => {
    item.setAttribute("aria-selected", String(i === index));
  });
  closeCustomSelectMenu(control);
  control.trigger.focus();
}

function handleCustomSelectKey(control, event) {
  if (control.select.disabled) return;
  const key = event.key;
  const options = $$(".select-option", control.menu);
  if (key === "ArrowDown" || key === "ArrowUp") {
    event.preventDefault();
    event.stopPropagation();
    if (control.menu.hidden) {
      openCustomSelectMenu(control);
      return;
    }
    const delta = key === "ArrowDown" ? 1 : -1;
    const start = control.activeIndex < 0 ? control.select.selectedIndex : control.activeIndex;
    const next = start < 0 ? 0 : (start + delta + options.length) % options.length;
    setCustomSelectActive(control, next);
    return;
  }
  if (key === "Home" || key === "End") {
    if (control.menu.hidden) return;
    event.preventDefault();
    event.stopPropagation();
    setCustomSelectActive(control, key === "Home" ? 0 : options.length - 1);
    return;
  }
  if (key === "Enter" || key === " ") {
    event.preventDefault();
    event.stopPropagation();
    if (control.menu.hidden) {
      openCustomSelectMenu(control);
      return;
    }
    if (control.activeIndex >= 0) chooseCustomSelectOption(control, control.activeIndex);
    return;
  }
  if (key === "Escape" && !control.menu.hidden) {
    event.preventDefault();
    event.stopPropagation();
    closeCustomSelectMenu(control);
    return;
  }
  if (key === "Tab" && !control.menu.hidden) closeCustomSelectMenu(control);
}

function updateVoiceStatus() {
  const el = $("#voice-status");
  if (!el) return;
  if (!tts.supported) {
    el.textContent = "当前浏览器不支持本地朗读。";
    return;
  }
  const count = tts.localVoices().length;
  el.textContent = count
    ? `检测到 ${count} 个设备自带音色；不会联网。`
    : "没有找到设备自带音色。可开启“系统默认朗读”，但部分系统会联网。";
}

// ---------------------------------------------------------------- 事件绑定

function bindEvents() {
  // 新建入口（侧栏与首页模块卡片）
  $$("[data-new]").forEach((node) => {
    node.addEventListener("click", () => startNew(node.dataset.new));
    node.addEventListener("keydown", (event) => {
      if (event.key !== "Enter" && event.key !== " ") return;
      // 首页卡片的真实按钮会自己把 Enter/Space 变成 click，卡片不再重复处理
      if (event.target.closest(".mode-card-hit")) return;
      event.preventDefault();
      startNew(node.dataset.new);
    });
  });

  $("#btn-home").addEventListener("click", () => {
    if (!state.viewingHome || state.viewingDashboard) showHome();
    closeSidebar();
  });
  $("#btn-dashboard")?.addEventListener("click", () => {
    showDashboard();
  });
  $("#stat-dashboard")?.addEventListener("click", () => {
    showDashboard();
  });
  $("#btn-dashboard-refresh")?.addEventListener("click", () => {
    loadDashboard({ force: true });
    loadDashboardHealth(true);
  });
  $("#btn-dash-diagnosis")?.addEventListener("click", () => {
    openDiagnosisFromDashboard();
  });
  $("#ops-mode-chat")?.addEventListener("click", () => {
    showOpsPane("chat");
  });
  $("#ops-mode-diagnosis")?.addEventListener("click", () => {
    showOpsPane("diagnosis");
  });
  $("#btn-diagnosis-refresh")?.addEventListener("click", () => {
    loadDiagnosis({ force: true });
  });
  $("#diag-task-list")?.addEventListener("click", (event) => {
    const button = event.target.closest("[data-diag-feedback]");
    if (!button) return;
    sendDiagnosisFeedback(button.dataset.taskId || "", button.dataset.diagFeedback || "", button);
  });
  $("#btn-diagnosis-submit")?.addEventListener("click", () => {
    submitDiagnosisTask();
  });
  $("#diag-note")?.addEventListener("keydown", (event) => {
    if (event.key === "Enter" && (event.ctrlKey || event.metaKey)) {
      event.preventDefault();
      submitDiagnosisTask();
    }
  });
  $("#btn-settings").addEventListener("click", openSettings);
  $("#btn-save-settings").addEventListener("click", saveSettings);
  $("#btn-rebuild-knowledge")?.addEventListener("click", rebuildKnowledgeBase);
  $("#btn-add-knowledge-doc")?.addEventListener("click", addKnowledgeTextDocument);
  $("#knowledge-file-input")?.addEventListener("change", uploadKnowledgeFile);
  $("#knowledge-doc-list")?.addEventListener("click", (event) => {
    const target = event.target instanceof Element
      ? event.target.closest("[data-knowledge-delete]")
      : null;
    if (target) deleteKnowledgeDocument(target.dataset.knowledgeDelete);
  });
  $$("[data-avatar-input]").forEach((input) => {
    input.addEventListener("change", (event) => {
      const mode = input.dataset.avatarInput;
      const file = event.target.files?.[0];
      event.target.value = "";
      if (file && ASSISTANT_MODES.includes(mode)) setAssistantAvatarFromFile(mode, file);
    });
  });
  $$("[data-avatar-clear]").forEach((button) => {
    button.addEventListener("click", () => {
      const mode = button.dataset.avatarClear;
      if (ASSISTANT_MODES.includes(mode)) clearAssistantAvatar(mode);
    });
  });
  $("#btn-test-voice").addEventListener("click", () => {
    tts.unlock();
    tts.speak("你好，这是本地朗读效果。", "voice-test", { ignoreMute: true });
  });
  $("#set-rate").addEventListener("input", () => { $("#out-rate").textContent = Number($("#set-rate").value).toFixed(1); });
  $("#set-pitch").addEventListener("input", () => { $("#out-pitch").textContent = Number($("#set-pitch").value).toFixed(1); });

  $$("[data-close]").forEach((node) => {
    node.addEventListener("click", () => closeModal(node.dataset.close));
  });
  $$(".modal").forEach((modal) => {
    modal.addEventListener("click", (event) => {
      if (event.target !== modal) return;
      const name = Object.entries(MODAL_IDS)
        .find(([, selector]) => selector === `#${modal.id}`)?.[0];
      if (name) closeModal(name);
    });
  });
  $("#confirm-ok").addEventListener("click", () => {
    const resolve = confirmResolver;
    confirmResolver = null;
    closeModal("confirm");
    resolve?.(true);
  });

  $("#btn-deep").addEventListener("click", toggleDeepReasoning);

  // 锚定在消息按钮旁的动作岛，一旦页面/消息区滚动就立刻收起，避免浮在旧位置。
  document.addEventListener("scroll", () => {
    if (actionIslandAnchor) hideActionIsland();
  }, { capture: true, passive: true });

  // 滚动条点亮：只响应真实鼠标滚轮，避免流式输出自动贴底把滚动条常亮。
  let scrollbarLitEl = null;
  let scrollbarLitTimer = 0;
  function scrollbarWheelTarget(start) {
    let el = start instanceof Element ? start : null;
    while (el && el !== document.body && el !== document.documentElement) {
      const style = getComputedStyle(el);
      if (/(auto|scroll|overlay)/.test(style.overflowY)
          && el.scrollHeight > el.clientHeight + 1) {
        return el;
      }
      el = el.parentElement;
    }
    const root = document.scrollingElement;
    return root && root.scrollHeight > root.clientHeight + 1 ? root : null;
  }
  document.addEventListener("wheel", (event) => {
    if (!event.deltaY) return;
    const target = scrollbarWheelTarget(event.target);
    if (!target) return;
    if (scrollbarLitEl && scrollbarLitEl !== target) {
      scrollbarLitEl.classList.remove("scrollbar-lit");
    }
    scrollbarLitEl = target;
    target.classList.add("scrollbar-lit");
    clearTimeout(scrollbarLitTimer);
    scrollbarLitTimer = window.setTimeout(() => {
      target.classList.remove("scrollbar-lit");
      if (scrollbarLitEl === target) scrollbarLitEl = null;
    }, 500);
  }, { capture: true, passive: true });

  $("#btn-tts").addEventListener("click", () => {
    settings.autoRead = !settings.autoRead;
    settings.ttsEnabled = settings.autoRead || settings.ttsEnabled;
    persistSettings();
    // 关闭开关应立即停止当前朗读，而不是等这一句读完
    if (!settings.autoRead && tts.isSpeaking()) tts.stop();
    if (settings.autoRead) tts.unlock();
    updateTtsButton();
    flashTopbarPill($("#btn-tts"));
  });

  $("#btn-menu").addEventListener("click", (event) => {
    toggleSidebarFromMenu(event.detail === 0);
  });
  $("#btn-close-sidebar").addEventListener("click", closeSidebar);
  $("#btn-collapse-sidebar").addEventListener("click", (event) => {
    if (document.body.classList.contains("sidebar-open")) closeSidebar();
    else setSidebarCollapsed(true, true, event.detail === 0);
  });
  $("#scrim").addEventListener("click", closeSidebar);
  window.addEventListener("resize", syncSidebarForViewport);
  window.addEventListener("pageshow", syncSidebarForViewport);
  // 内嵌浏览器分栏宽度变化有时不触发 window.resize，用 ResizeObserver 兜底同步侧栏状态
  if (typeof ResizeObserver === "function") {
    new ResizeObserver(() => syncSidebarForViewport()).observe(document.documentElement);
  }

  $("#btn-back").addEventListener("click", showHome);
  $("#btn-stop").addEventListener("click", stopGeneration);
  $("#composer").addEventListener("submit", (event) => { event.preventDefault(); submitMessage(); });

  const input = $("#input");
  let composing = false;
  input.addEventListener("compositionstart", () => { composing = true; });
  input.addEventListener("compositionend", () => { composing = false; });
  input.addEventListener("input", () => { autoGrow(); syncSendButton(); });
  input.addEventListener("keydown", (event) => {
    if (event.key !== "Enter" || !event.shiftKey) return;
    if (event.isComposing || composing) return;
    // Enter 换行；Shift+Enter 发送。触屏设备同样可用发送按钮。
    event.preventDefault();
    submitMessage();
  });

  $("#messages").addEventListener("click", onMessageClick);
  $("#messages").addEventListener("click", (event) => {
    // 手机上点空白处收起键盘，避免屏幕被输入区长期占掉一半
    if (!window.matchMedia("(pointer: coarse)").matches) return;
    if (event.target.closest(".msg")) return;
    const active = document.activeElement;
    if (active && /INPUT|TEXTAREA/.test(active.tagName)) active.blur();
  });
  $("#messages").addEventListener("scroll", () => {
    const box = $("#messages");
    const current = box.scrollTop;
    if (current < state.lastScrollTop - 1) {
      state.stickToBottom = false;
    } else if (isNearBottom(16)) {
      state.stickToBottom = true;
    }
    state.lastScrollTop = current;
    updateJumpButton();
  }, { passive: true });
  $("#messages").addEventListener("wheel", (event) => {
    if (event.deltaY < 0) {
      state.stickToBottom = false;
      updateJumpButton();
    }
  }, { passive: true });
  $("#messages").addEventListener("touchstart", (event) => {
    const touch = event.touches[0];
    state.lastTouchY = touch ? touch.clientY : null;
  }, { passive: true });
  $("#messages").addEventListener("touchmove", (event) => {
    const touch = event.touches[0];
    if (!touch) return;
    if (state.lastTouchY !== null && touch.clientY > state.lastTouchY + 6) {
      state.stickToBottom = false;
      updateJumpButton();
    }
    state.lastTouchY = touch.clientY;
  }, { passive: true });
  $("#messages").addEventListener("touchend", () => {
    state.lastTouchY = null;
  }, { passive: true });
  $("#btn-jump").addEventListener("click", () => scrollToBottom(true));

  $("#conv-list").addEventListener("click", onConversationListClick);
  $("#conv-list").addEventListener("keydown", (event) => {
    if (event.key !== "Enter" && event.key !== " ") return;
    const item = event.target.closest(".conv-item");
    if (!item || event.target.closest(".conv-del")) return;
    event.preventDefault();
    openConversation(item.dataset.id);
  });

  $("#conv-search").addEventListener("input", (event) => {
    state.conversationQuery = event.currentTarget.value;
    renderConversationList();
  });
  $("#conv-search").addEventListener("keydown", (event) => {
    if (event.key !== "Escape") return;
    event.currentTarget.value = "";
    state.conversationQuery = "";
    renderConversationList();
  });
  $("#conv-search-clear").addEventListener("click", () => {
    const search = $("#conv-search");
    search.value = "";
    state.conversationQuery = "";
    renderConversationList();
    search.focus();
  });

  // 首次用户手势解锁 iOS 朗读
  document.addEventListener("pointerdown", () => tts.unlock(), { once: true });

  document.addEventListener("keydown", (event) => {
    if (event.key === "Tab") {
      const modal = activeModal();
      if (!modal) return;
      const items = focusableIn(modal);
      if (!items.length) return;
      const first = items[0];
      const last = items[items.length - 1];
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      } else if (!modal.contains(document.activeElement)) {
        event.preventDefault();
        first.focus();
      }
      return;
    }
    if (event.key !== "Escape") return;
    if (!$("#confirm-modal").hidden) {
      closeModal("confirm");
      return;
    }
    if (!$("#settings-modal").hidden) {
      closeModal("settings");
      return;
    }
    if (document.body.classList.contains("sidebar-open")) {
      closeSidebar();
    }
  });
}

// ---------------------------------------------------------------- 首页 / 列表

async function loadConversations() {
  try {
    const list = await api.listConversations();
    state.conversations = list;
    state.conversationsError = null;
    renderConversationList();
    updateHomeStats();
  } catch (error) {
    state.conversationsError = error;
    renderConversationList();
    handleApiError(error);
  }
}

function listErrorHtml(kind, label) {
  const safeLabel = escapeHtml(label);
  return `<div class="list-error" role="alert">
    <button type="button" class="list-retry" data-action="retry-${kind}"
      aria-label="${safeLabel}加载失败，点击重试" title="点击重新加载${safeLabel}">
      <span class="list-retry-dot" aria-hidden="true"></span>
      <span class="list-retry-text">${safeLabel}加载失败</span>
      <span class="list-retry-divider" aria-hidden="true"></span>
      <span class="list-retry-cta">重试</span>
      <svg class="list-retry-arrow" viewBox="0 0 24 24" aria-hidden="true"><path d="M5 12h13M13 6l6 6-6 6"/></svg>
    </button></div>`;
}

// ---------------------------------------------------------------- 助手头像
// 四种模式各自独立的服务端头像；一端上传后，其它端通过资产 SSE 按模式同步。

async function hydrateAssistantAvatar(el, mode) {
  if (!el) return;
  const targetMode = ASSISTANT_MODES.includes(mode) ? mode : "chat";
  const src = assistantAvatarSrc(targetMode);
  if (src) {
    el.style.backgroundImage = `url("${src}")`;
    el.classList.add("has-image");
    el.textContent = "";
  } else {
    el.style.backgroundImage = "";
    el.classList.remove("has-image");
    el.textContent = assistantName(targetMode).trim().slice(0, 1);
  }
}

/** 上传图裁成正方形并压到 128px PNG，避免 localStorage 被大图塞爆。 */
function setAssistantAvatarFromFile(mode, file) {
  if (!ASSISTANT_MODES.includes(mode)) return;
  const label = ASSISTANT_MODE_LABELS[mode] || "助手";
  if (!file || !file.type.startsWith("image/")) {
    feedback("请选择图片文件", "error");
    return;
  }
  if (file.size > 13 * 1024 * 1024) {
    feedback("头像不能超过 13MB", "error");
    return;
  }
  const objectUrl = URL.createObjectURL(file);
  const image = new Image();
  image.onload = () => {
    try {
      const size = 128;
      const canvas = document.createElement("canvas");
      canvas.width = size;
      canvas.height = size;
      const ctx = canvas.getContext("2d");
      const side = Math.min(image.naturalWidth, image.naturalHeight);
      const sx = (image.naturalWidth - side) / 2;
      const sy = (image.naturalHeight - side) / 2;
      ctx.drawImage(image, sx, sy, side, side, 0, 0, size, size);
      const dataUrl = canvas.toDataURL("image/png");
      settings.assistantAvatars[mode] = dataUrl;
      persistSettings();
      // 先在本机显示新头像，再把同一张 PNG 上传到服务端，电脑端下次同步即可看到
      setAssistantAvatarObjectUrl(mode, "");
      uploadAssistantAvatarDataUrl(mode, dataUrl)
        .then((version) => {
          if (!version) throw new Error("头像同步失败，请稍后重试");
          settings.assistantAvatarVersions[mode] = String(version);
          persistSettings();
          feedback(`${label}头像已更新并同步`);
        })
        .catch((error) => {
          feedback(`${label}头像已保存到本机，但同步失败：` + (error.message || "请稍后重试"), "error");
        });
    } catch {
      feedback("头像处理失败，请换一张图片", "error");
    } finally {
      URL.revokeObjectURL(objectUrl);
    }
  };
  image.onerror = () => {
    URL.revokeObjectURL(objectUrl);
    feedback("图片读取失败", "error");
  };
  image.src = objectUrl;
}

function renderHome() {
  toggleView();
  renderConversationList();
  updateHomeStats();
}

function updateHomeStats() {
  const total = state.conversations.length;
  const generating = state.conversations.filter((item) => item.generating).length;
  const totalEl = $("#stat-conversations");
  if (totalEl) totalEl.textContent = String(total);
  const genEl = $("#stat-generating");
  if (genEl) genEl.textContent = String(generating);
  const tokenEl = $("#stat-token");
  const tokenMeta = $("#stat-token-meta");
  if (tokenEl) {
    const configured = Boolean(getToken());
    tokenEl.textContent = configured ? "已配置" : "未配置";
    tokenEl.classList.toggle("is-ok", configured);
    tokenEl.classList.toggle("is-warn", !configured);
    if (tokenMeta) tokenMeta.textContent = configured ? "已配置，请求会自动携带" : "本机调试可不填；正式部署需配置";
  }
}

// ---------------------------------------------------------------- 数据实时看板
// 所有数据来自后台巡检遥测（每轮巡检采集 Prometheus + AI 判定后写入内存），
// 前端每 10 秒读取一次聚合接口；不在轮询时重复触发 Prometheus 查询。

function dashToneClass(tone) {
  switch (tone) {
    case "ok": return "is-ok";
    case "warn": return "is-warn";
    case "danger": return "is-danger";
    case "info": return "is-info";
    default: return "is-unknown";
  }
}

function dashStatusInfo(status, inspecting = false) {
  if (inspecting) {
    return { label: "巡检中", tone: "info", note: "正在采集并判定本轮指标" };
  }
  const key = String(status || "unknown").toLowerCase();
  switch (key) {
    case "normal": return { label: "正常", tone: "ok", note: "" };
    case "degraded_normal": return { label: "正常（规则）", tone: "info", note: "AI 正忙，本轮按固定阈值判断为正常" };
    case "warning": return { label: "警告", tone: "warn", note: "" };
    case "degraded_warning": return { label: "警告（规则）", tone: "warn", note: "AI 正忙，本轮按固定阈值判断为警告" };
    case "critical": return { label: "严重", tone: "danger", note: "" };
    case "degraded_critical": return { label: "严重（规则）", tone: "danger", note: "AI 正忙，本轮按固定阈值判断为严重" };
    case "unknown":
    case "degraded_unknown":
      return { label: "未能判定", tone: "unknown", note: "本轮缺少有效判定依据" };
    case "blind":
    case "degraded_blind":
      return { label: "指标缺失", tone: "warn", note: "本轮没有读取到 Prometheus 监控指标" };
    case "parse_error":
    case "degraded_parse_error":
      return { label: "判定异常", tone: "danger", note: "AI 返回的结果无法识别" };
    case "error": return { label: "巡检失败", tone: "danger", note: "本轮采集与判定均失败" };
    case "pending": return { label: "等待数据", tone: "unknown", note: "等待首轮巡检完成" };
    default: return { label: status || "未知", tone: "unknown", note: "" };
  }
}

function dashNum(value) {
  const n = Number(value);
  return Number.isFinite(n) ? n : -1;
}

function dashPct(value) {
  const n = dashNum(value);
  return n >= 0 ? `${(n * 100).toFixed(1)}%` : "--";
}

function dashTime(value) {
  if (!value) return "--:--";
  const d = new Date(value);
  if (Number.isNaN(d.getTime())) return "--:--";
  return d.toLocaleTimeString("zh-CN", { hour12: false, hour: "2-digit", minute: "2-digit", second: "2-digit" });
}

function dashRelative(value) {
  if (!value) return "";
  const ms = Date.now() - new Date(value).getTime();
  if (!Number.isFinite(ms) || ms < 0) return "刚刚";
  const sec = Math.floor(ms / 1000);
  if (sec < 10) return "刚刚";
  if (sec < 60) return `${sec} 秒前`;
  const min = Math.floor(sec / 60);
  if (min < 60) return `${min} 分钟前`;
  return `${Math.floor(min / 60)} 小时前`;
}

function dashDuration(ms) {
  const n = Number(ms);
  if (!Number.isFinite(n) || n < 0) return "--";
  if (n < 1000) return `${Math.round(n)} ms`;
  return `${(n / 1000).toFixed(n < 10000 ? 2 : 1)} s`;
}

function dashDurationSeconds(seconds) {
  const n = Math.max(0, Math.round(Number(seconds) || 0));
  if (n < 60) return `${n} 秒`;
  const m = Math.floor(n / 60);
  if (m < 60) return `${m} 分 ${n % 60} 秒`;
  return `${Math.floor(m / 60)} 小时 ${m % 60} 分`;
}

function selectedDashboardTarget(targets) {
  const names = targets.map((t) => t.name).filter(Boolean);
  if (!state.dashboardTarget || !names.includes(state.dashboardTarget)) {
    state.dashboardTarget = names[0] || "";
  }
  return state.dashboardTarget;
}

function updateDashboardTeaserFromData(data) {
  const valueEl = $("#stat-dashboard-value");
  const metaEl = $("#stat-dashboard-meta");
  if (!valueEl || !data) return;
  const insp = data.inspection || {};
  const info = dashStatusInfo(insp.status, Boolean(insp.inspecting));
  valueEl.textContent = info.label;
  valueEl.className = `stat-value ${dashToneClass(info.tone)}`;
  if (metaEl) {
    const parts = [];
    if (insp.timestamp) parts.push(`最近 ${dashRelative(insp.timestamp)}更新`);
    else if (insp.inspecting) parts.push("正在执行首轮巡检");
    parts.push("每分钟自动巡检");
    metaEl.textContent = parts.join(" · ");
  }
}

async function refreshDashboardTeaser() {
  try {
    const data = await api.dashboardOverview();
    if (data) updateDashboardTeaserFromData(data);
  } catch {
    /* 首页卡片保持默认入口，不因看板接口异常打断首页 */
  }
}

async function loadDashboard({ silent = false, force = false } = {}) {
  if (!state.viewingDashboard && !force) return;
  const seq = ++state.dashboardRequestSeq;
  state.dashboardLoading = true;
  const btn = $("#btn-dashboard-refresh");
  if (btn && !silent) {
    btn.disabled = true;
    btn.textContent = "刷新中…";
  }
  try {
    const data = await api.dashboardOverview();
    if (seq !== state.dashboardRequestSeq) return;
    state.dashboardData = data;
    state.dashboardError = null;
    const errEl = $("#dash-error");
    if (errEl) errEl.hidden = true;
    renderDashboard();
    updateDashboardTeaserFromData(data);
  } catch (error) {
    if (seq !== state.dashboardRequestSeq) return;
    state.dashboardError = error;
    if (state.viewingDashboard) showDashboardError(error);
  } finally {
    if (seq === state.dashboardRequestSeq) {
      state.dashboardLoading = false;
      if (btn) {
        btn.disabled = false;
        btn.textContent = "立即刷新";
      }
    }
  }
}

async function loadDashboardHealth(force = false) {
  if (!state.viewingDashboard) return;
  const now = Date.now();
  if (!force && now - state.lastDashboardHealthAt < 25000) return;
  try {
    const health = await api.healthCheck();
    state.dashboardHealthData = health;
    state.lastDashboardHealthAt = Date.now();
    if (state.viewingDashboard) renderDashboardHealth(health);
  } catch (error) {
    if (state.viewingDashboard && (force || !state.dashboardHealthData)) {
      const box = $("#dash-health");
      if (box) {
        box.innerHTML = `<div class="dash-empty">依赖服务状态读取失败：${escapeHtml(error?.message || "请稍后重试")}</div>`;
      }
      const time = $("#dash-health-time");
      if (time) time.textContent = "读取失败";
    }
  }
}

function showDashboardError(error) {
  const box = $("#dash-error");
  if (box) {
    box.hidden = false;
    box.textContent = `看板数据加载失败：${error?.message || "请稍后重试"}`;
  }
  if (!state.dashboardData) {
    renderDashboardPlaceholders("暂时无法读取巡检数据，请点击“立即刷新”重试。");
    const statusEl = $("#dash-status");
    if (statusEl) {
      statusEl.textContent = "读取失败";
      statusEl.className = "stat-value is-danger";
    }
    const metaEl = $("#dash-status-meta");
    if (metaEl) metaEl.textContent = "服务暂时无法连接";
  }
}

function renderDashboardPlaceholders(message) {
  const html = `<div class="dash-empty">${escapeHtml(message)}</div>`;
  ["#dash-targets", "#dash-trend", "#dash-incidents"].forEach((selector) => {
    const el = $(selector);
    if (el) el.innerHTML = html;
  });
  const health = $("#dash-health");
  if (health && !state.dashboardHealthData) {
    health.innerHTML = `<div class="dash-empty">正在读取服务健康状态…</div>`;
  }
}

function renderDashboard() {
  const data = state.dashboardData;
  if (!data) {
    renderDashboardPlaceholders("正在读取巡检数据…");
    return;
  }
  const insp = data.inspection || {};
  const stats = data.stats || {};
  const targets = Array.isArray(data.targets) ? data.targets : [];
  const history = Array.isArray(data.history) ? data.history : [];
  const incidents = Array.isArray(data.incidents) ? data.incidents : [];
  const inspecting = Boolean(insp.inspecting);

  const info = dashStatusInfo(insp.status, inspecting);
  const statusEl = $("#dash-status");
  if (statusEl) {
    statusEl.textContent = info.label;
    statusEl.className = `stat-value ${dashToneClass(info.tone)}`;
  }
  const statusMeta = $("#dash-status-meta");
  if (statusMeta) {
    const parts = [];
    if (insp.timestamp) parts.push(`最近完成 ${dashTime(insp.timestamp)}`);
    if (insp.inspecting) parts.push("新一轮巡检进行中");
    if (insp.degraded) parts.push("本轮 AI 未参与，按规则判断");
    if (info.note) parts.push(info.note);
    if (!parts.length) parts.push("等待首轮巡检完成…");
    statusMeta.textContent = parts.join(" · ");
  }

  const durationEl = $("#dash-duration");
  if (durationEl) durationEl.textContent = dashDuration(insp.durationMs);
  const durationMeta = $("#dash-duration-meta");
  if (durationMeta) {
    durationMeta.textContent = insp.degraded
      ? "本轮 AI 未参与，按固定规则判断 · 巡检周期约 60 秒"
      : `采集指标 + AI 判断 · 周期约 ${Number(insp.intervalSeconds) || 60} 秒`;
  }

  const targetCountEl = $("#dash-target-count");
  if (targetCountEl) targetCountEl.textContent = String(stats.targetCount ?? targets.length);
  const targetMeta = $("#dash-target-meta");
  if (targetMeta) {
    targetMeta.textContent = targets.length
      ? targets.map((t) => t.name).join(" · ")
      : "当前应用默认在监控范围内";
  }

  const activeIncidents = Number(stats.activeIncidents) || 0;
  const totalIncidents = Number(stats.totalIncidents);
  const resolvedIncidents = Math.max(0, (Number.isFinite(totalIncidents) ? totalIncidents : incidents.length) - activeIncidents);
  const incidentEl = $("#dash-incident-count");
  if (incidentEl) {
    incidentEl.textContent = String(activeIncidents);
    const hasCritical = incidents.some((inc) => inc.status !== "RESOLVED"
      && String(inc.severity || "").toLowerCase() === "critical");
    incidentEl.className = `stat-value${hasCritical ? " is-danger" : activeIncidents > 0 ? " is-warn" : ""}`;
  }
  const incidentMeta = $("#dash-incident-meta");
  if (incidentMeta) {
    incidentMeta.textContent = resolvedIncidents > 0
      ? `近 1 小时已恢复 ${resolvedIncidents} 条`
      : "当前没有活跃异常事件";
  }
  const incidentBadge = $("#dash-incident-badge");
  if (incidentBadge) incidentBadge.textContent = activeIncidents > 0 ? `${activeIncidents} 条活跃` : "无活跃事件";

  const liveText = $("#dash-live-text");
  if (liveText) liveText.textContent = "每 10 秒自动刷新";
  const livePill = $("#dash-live-pill");
  if (livePill) livePill.title = `最近刷新：${dashTime(data.generatedAt)}`;

  renderDashboardTargets(targets, history, insp);
  renderDashboardTrend(targets, history);
  renderDashboardIncidents(incidents);
  renderDashboardHealth(state.dashboardHealthData);
}

function renderDashboardTargets(targets, history, insp) {
  const box = $("#dash-targets");
  const tabs = $("#dash-target-tabs");
  const selected = selectedDashboardTarget(targets);
  if (tabs) {
    if (targets.length > 1) {
      tabs.hidden = false;
      tabs.innerHTML = targets.map((t) => `
        <button type="button" class="dash-target-tab${t.name === selected ? " is-active" : ""}"
          role="tab" aria-selected="${t.name === selected}" data-dash-target="${escapeHtml(t.name)}">${escapeHtml(t.name)}</button>`).join("");
      $$("[data-dash-target]", tabs).forEach((btn) => {
        btn.addEventListener("click", () => {
          state.dashboardTarget = btn.dataset.dashTarget || "";
          renderDashboard();
        });
      });
    } else {
      tabs.hidden = true;
      tabs.innerHTML = "";
    }
  }
  if (!box) return;
  if (!targets.length) {
    box.innerHTML = `<div class="dash-empty">${insp?.inspecting
      ? "首轮巡检正在采集指标，稍后自动显示。"
      : "尚未收到巡检指标，后台会在启动后完成首轮采集。"}</div>`;
    return;
  }

  const metricTime = dashTime(insp?.snapshotAt || insp?.timestamp);
  box.innerHTML = targets.map((target) => {
    const m = target.metrics || {};
    const st = dashStatusInfo(target.status, false);
    const cpu = dashNum(m.cpuUsage);
    const heap = dashNum(m.heapUsage);
    const qps = dashNum(m.qpsLast1m);
    const maxReq = dashNum(m.maxRequestSeconds);
    const blocked = dashNum(m.blockedThreads);
    const gc = dashNum(m.gcCountLast5m);
    const has = (v) => v >= 0;
    const pctWidth = (v) => `${Math.max(0, Math.min(100, v * 100)).toFixed(1)}%`;

    const tiles = [
      dashMetricTile("CPU 使用率", "超过 90% 警告", dashPct(cpu), pctWidth(cpu),
        has(cpu) ? (cpu > 0.95 ? "is-danger" : cpu > 0.90 ? "is-warn" : "") : "", cpu),
      dashMetricTile("内存使用率", "超过 90% 警告", dashPct(heap), pctWidth(heap),
        has(heap) ? (heap > 0.95 ? "is-danger" : heap > 0.90 ? "is-warn" : "") : "", heap),
      dashMetricTile("阻塞线程", "大于 0 需关注", has(blocked) ? String(Math.round(blocked)) : "--", null,
        blocked > 0 ? "is-danger" : "", blocked),
      dashMetricTile("最大请求耗时", "超过 5 秒算慢接口", has(maxReq) ? `${maxReq.toFixed(2)} s` : "--", null,
        has(maxReq) && maxReq > 5 ? "is-warn" : "", maxReq),
      dashMetricTile("1 分钟 QPS", "近 1 分钟平均", has(qps) ? qps.toFixed(2) : "--", null, "", qps),
      dashMetricTile("5 分钟 GC 次数", "超过 10 次警告", has(gc) ? String(Math.round(gc)) : "--", null,
        has(gc) && gc > 10 ? "is-warn" : "", gc),
    ].join("");

    const genEntries = Object.entries(target.heapMemoryByGen || {})
      .filter(([, bytes]) => Number.isFinite(Number(bytes)) && Number(bytes) >= 0);
    const genHtml = genEntries.length
      ? `<div class="dash-heap-gen">${genEntries.map(([gen, bytes]) =>
        `<span class="dash-heap-chip">${escapeHtml(gen)} <b>${(Number(bytes) / 1048576).toFixed(1)} MB</b></span>`).join("")}</div>`
      : "";
    const note = target.error
      ? `采集失败：${target.error}`
      : (target.observable === false ? "本轮没有读取到有效指标（Prometheus 未返回数据）" : "");
    const noteHtml = note ? `<div class="dash-target-note">${escapeHtml(note)}</div>` : "";

    return `<article class="dash-target">
      <header class="dash-target-head">
        <div class="dash-target-name">
          <span>${escapeHtml(target.name)}</span>
          <span class="dash-status-pill ${dashToneClass(st.tone)}">${escapeHtml(st.label)}</span>
        </div>
        <span class="dash-target-time">指标时间 ${metricTime}</span>
      </header>
      <div class="dash-metrics-grid">${tiles}</div>
      ${genHtml}
      ${noteHtml}
    </article>`;
  }).join("");
}

function dashMetricTile(label, hint, valueText, meterWidth, tone, rawValue) {
  const hasValue = Number.isFinite(Number(rawValue)) && Number(rawValue) >= 0;
  const meter = meterWidth != null
    ? `<div class="dash-meter"><span style="width:${hasValue ? meterWidth : "0%"}"></span></div>`
    : "";
  return `<div class="dash-metric${tone ? ` ${tone}` : ""}${hasValue ? "" : " is-muted"}">
    <div class="dash-metric-label"><span>${escapeHtml(label)}</span><span title="${escapeHtml(hint)}">${escapeHtml(hint)}</span></div>
    <div class="dash-metric-value">${escapeHtml(valueText)}</div>
    ${meter}
  </div>`;
}

function renderDashboardTrend(targets, history) {
  const box = $("#dash-trend");
  if (!box) return;
  const targetName = selectedDashboardTarget(targets);
  if (!targetName) {
    box.innerHTML = `<div class="dash-empty">暂无可绘制的指标趋势。</div>`;
    return;
  }
  const points = (history || []).map((entry) => {
    const statePoint = entry?.targets?.[targetName];
    if (!statePoint) return null;
    return {
      at: entry.at,
      cpu: dashNum(statePoint.cpuUsage),
      heap: dashNum(statePoint.heapUsage),
      observable: statePoint.observable !== false,
    };
  }).filter(Boolean);

  if (points.length < 2) {
    box.innerHTML = `<div class="dash-chart-empty">
      <strong>${points.length ? "已记录 1 轮" : "等待趋势数据"}</strong>
      <span>每轮巡检结束后追加数据点，约 1 分钟后可看到趋势曲线。</span>
    </div>`;
    return;
  }

  const width = 640;
  const height = 226;
  const pad = { left: 38, right: 14, top: 14, bottom: 26 };
  const plotW = width - pad.left - pad.right;
  const plotH = height - pad.top - pad.bottom;
  const xAt = (i) => pad.left + (points.length === 1 ? plotW / 2 : (plotW * i) / (points.length - 1));
  const yAt = (v) => pad.top + plotH * (1 - Math.max(0, Math.min(1, v)));

  const gridLines = [0, 0.25, 0.5, 0.75, 1].map((ratio) => {
    const y = yAt(ratio);
    const label = `${Math.round(ratio * 100)}%`;
    return `<line x1="${pad.left}" y1="${y.toFixed(1)}" x2="${width - pad.right}" y2="${y.toFixed(1)}"
      stroke="rgba(148,163,184,${ratio === 0 ? "0.42" : "0.18"})" stroke-width="1" ${ratio === 0 ? "" : 'stroke-dasharray="3 5"'}/>
      <text x="${pad.left - 7}" y="${(y + 3.5).toFixed(1)}" text-anchor="end" class="dash-chart-axis">${label}</text>`;
  }).join("");

  const pathFor = (key) => {
    let d = "";
    let pen = false;
    points.forEach((p, i) => {
      const v = p[key];
      if (!(v >= 0)) { pen = false; return; }
      d += `${pen ? "L" : "M"}${xAt(i).toFixed(1)},${yAt(v).toFixed(1)}`;
      pen = true;
    });
    return d;
  };

  const dotFor = (key, color) => {
    for (let i = points.length - 1; i >= 0; i -= 1) {
      const v = points[i][key];
      if (v >= 0) {
        return `<circle cx="${xAt(i).toFixed(1)}" cy="${yAt(v).toFixed(1)}" r="3.6" fill="${color}" stroke="#fff" stroke-width="1.6"/>`;
      }
    }
    return "";
  };

  const labels = [0, Math.floor((points.length - 1) / 2), points.length - 1];
  const xLabels = labels.map((idx, pos) => {
    const anchor = pos === 0 ? "start" : pos === labels.length - 1 ? "end" : "middle";
    return `<text x="${xAt(idx).toFixed(1)}" y="${height - 7}" text-anchor="${anchor}" class="dash-chart-axis">${dashTime(points[idx].at).slice(0, 5)}</text>`;
  }).join("");

  const last = points[points.length - 1];
  const cpuPath = pathFor("cpu");
  const heapPath = pathFor("heap");
  const svg = `<svg viewBox="0 0 ${width} ${height}" role="img" aria-label="CPU 与内存使用率趋势">
    <defs>
      <linearGradient id="dashCpuStroke" x1="0" y1="0" x2="1" y2="0">
        <stop offset="0%" stop-color="#60a5fa"/><stop offset="100%" stop-color="#2563eb"/>
      </linearGradient>
      <linearGradient id="dashHeapStroke" x1="0" y1="0" x2="1" y2="0">
        <stop offset="0%" stop-color="#2dd4bf"/><stop offset="100%" stop-color="#0d9488"/>
      </linearGradient>
    </defs>
    ${gridLines}
    ${xLabels}
    ${cpuPath ? `<path d="${cpuPath}" fill="none" stroke="url(#dashCpuStroke)" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>` : ""}
    ${heapPath ? `<path d="${heapPath}" fill="none" stroke="url(#dashHeapStroke)" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" stroke-dasharray="5 4"/>` : ""}
    ${dotFor("cpu", "#2563eb")}
    ${dotFor("heap", "#0d9488")}
  </svg>`;

  box.innerHTML = `<div class="dash-chart">${svg}</div>
    <div class="dash-trend-foot">
      <span>已记录 ${points.length} 轮</span>
      <span>最新 CPU ${dashPct(last.cpu)} · 内存 ${dashPct(last.heap)}</span>
    </div>`;
}

function renderDashboardIncidents(incidents) {
  const box = $("#dash-incidents");
  if (!box) return;
  if (!incidents.length) {
    box.innerHTML = `<div class="dash-empty">近期没有巡检事件。指标越线或判定异常时会自动记录在这里。</div>`;
    return;
  }
  const stateLabels = { NEW: "新发现", ACTIVE: "持续中", RESOLVED: "已恢复" };
  box.innerHTML = incidents.map((inc) => {
    const severity = String(inc.severity || "warning").toLowerCase();
    const severityTone = severity === "critical" ? "danger" : "warn";
    const severityLabel = severity === "critical" ? "严重" : severity === "warning" ? "警告" : severity;
    const resolved = inc.status === "RESOLVED";
    const stateLabel = stateLabels[inc.status] || inc.status || "未知";
    // 无目标前缀的事件（如 AI 引擎不可用）属于巡检系统自身，写“范围”比“目标：全局”更好懂
    const scopeLabel = inc.target ? `目标：${inc.target}` : "范围：巡检系统自身";
    // 已恢复事件用“已恢复”作为主状态标签，严重级别降到元信息里，避免出现“警告 + 已恢复”并存
    const pillLabel = resolved ? "已恢复" : severityLabel;
    const pillTone = resolved ? "ok" : severityTone;
    const headState = resolved ? "" : stateLabel;
    const timePrefix = resolved ? "恢复于 " : "更新于 ";
    const durationPrefix = resolved ? "共持续 " : "已持续 ";
    // 处置建议只在事件未恢复时给出：已恢复的记录看原因即可，避免“已恢复 + 请检查”自相矛盾
    const suggestion = !resolved && inc.suggestion && inc.suggestion !== "N/A" ? inc.suggestion : "";
    return `<article class="dash-incident${resolved ? " is-resolved" : ""}">
      <div class="dash-incident-head">
        <span class="dash-status-pill ${dashToneClass(pillTone)}">${escapeHtml(pillLabel)}</span>
        ${headState ? `<span class="dash-incident-state">${escapeHtml(headState)}</span>` : ""}
        <span class="dash-incident-time">${timePrefix}${dashTime(inc.lastSeen)}</span>
      </div>
      <div class="dash-incident-title">${escapeHtml(inc.summary || "巡检发现异常")}</div>
      ${inc.rootCause ? `<div class="dash-incident-cause">${escapeHtml(inc.rootCause)}</div>` : ""}
      ${suggestion ? `<div class="dash-incident-suggest">${escapeHtml(suggestion)}</div>` : ""}
      <div class="dash-incident-meta">
        <span>${escapeHtml(scopeLabel)}</span>
        ${resolved ? `<span>恢复前级别：${escapeHtml(severityLabel)}</span>` : ""}
        <span>${durationPrefix}${dashDurationSeconds(inc.durationSeconds)}</span>
      </div>
    </article>`;
  }).join("");
}

function renderDashboardHealth(data) {
  const box = $("#dash-health");
  if (!box) return;
  if (!data) {
    box.innerHTML = `<div class="dash-empty">正在读取服务健康状态…</div>`;
    return;
  }
  const timeEl = $("#dash-health-time");
  if (timeEl && state.lastDashboardHealthAt) {
    timeEl.textContent = dashTime(new Date(state.lastDashboardHealthAt).toISOString());
  }
  const serviceDefs = [
    ["Prometheus 监控", data.prometheus],
    ["AI 引擎（Ollama）", data.ollama],
    ["向量库（Milvus）", data.milvus],
  ];
  const serviceHtml = serviceDefs.map(([name, item]) => {
    const raw = String(item?.status || "UNKNOWN").toUpperCase();
    const label = raw === "UP" ? "在线" : raw === "WARNING" ? "响应异常" : raw === "DOWN" ? "离线" : "未知";
    const tone = raw === "UP" ? "ok" : raw === "WARNING" ? "warn" : "danger";
    const sub = raw === "UP" ? ""
      : raw === "WARNING" ? (item?.detail || "响应超时或返回异常")
        : raw === "DOWN" ? (item?.detail || "无法连接，请检查服务是否启动")
          : "";
    const subHtml = sub ? `<span class="dash-health-sub">${escapeHtml(sub)}</span>` : "";
    return `<div class="dash-health-item">
      <span class="dash-health-name"><i class="dash-health-dot ${dashToneClass(tone)}"></i>${escapeHtml(name)}</span>
      <span class="dash-health-status ${dashToneClass(tone)}">${escapeHtml(label)}</span>
      ${subHtml}
    </div>`;
  }).join("");

  const jvm = data.jvmMemory || {};
  const disk = data.diskSpace || {};
  const heapPct = Math.max(0, Math.min(100, Number(jvm.usagePercent) || 0));
  const diskTotal = Number(disk.totalGB) || 0;
  const diskFree = Number(disk.freeGB) || 0;
  const diskUsedPct = diskTotal > 0 ? Math.max(0, Math.min(100, ((diskTotal - diskFree) / diskTotal) * 100)) : 0;
  const resourcesHtml = `<div class="dash-resource">
      <div class="dash-resource-head"><span>应用内存占用</span><b>${escapeHtml(String(jvm.usedMB ?? "--"))} / ${escapeHtml(String(jvm.maxMB ?? "--"))} MB</b></div>
      <div class="dash-meter"><span style="width:${heapPct.toFixed(1)}%"></span></div>
    </div>
    <div class="dash-resource">
      <div class="dash-resource-head"><span>磁盘可用</span><b>${escapeHtml(String(disk.freeGB ?? "--"))} / ${escapeHtml(String(disk.totalGB ?? "--"))} GB</b></div>
      <div class="dash-meter"><span style="width:${diskUsedPct.toFixed(1)}%"></span></div>
    </div>`;

  box.innerHTML = `<div class="dash-health-grid">${serviceHtml}</div>${resourcesHtml}`;
}

// ---------------------------------------------------------------- 深度诊断
// 手动提交深度诊断任务 + 最近任务列表；列表来自内存态，有排队/推理中任务时随 syncTick 自动刷新。

function diagnosisHasInflight() {
  return state.diagnosisTasks.some((task) => task.status === "PENDING" || task.status === "RUNNING");
}

function diagDateTime(value) {
  if (!value) return "—";
  const d = new Date(value);
  if (Number.isNaN(d.getTime())) return String(value);
  return d.toLocaleString("zh-CN", {
    hour12: false, month: "2-digit", day: "2-digit",
    hour: "2-digit", minute: "2-digit", second: "2-digit",
  });
}

function diagnosisStatusMeta(status) {
  switch (status) {
    case "PENDING": return { label: "排队中", tone: "info" };
    case "RUNNING": return { label: "分析中", tone: "info" };
    case "SUCCEEDED": return { label: "已完成", tone: "ok" };
    case "FAILED": return { label: "失败", tone: "danger" };
    default: return { label: status || "未知", tone: "unknown" };
  }
}

function diagnosisTriggerLabel(trigger) {
  const labels = {
    manual: "手动提交",
    parse_fail: "分析结果无法识别时自动触发",
    low_confidence: "AI 把握不足时自动触发",
    persistent: "故障持续时自动触发",
    critical_write: "建议含写操作时自动触发",
  };
  return labels[trigger] || trigger || "未知来源";
}

async function loadDiagnosis({ silent = false, force = false } = {}) {
  if (!isOpsDiagnosisPane() && !force) return;
  const seq = ++state.diagnosisRequestSeq;
  const btn = $("#btn-diagnosis-refresh");
  if (!silent) {
    state.diagnosisLoading = true;
    state.diagnosisError = null;
    state.diagnosisLoadFailed = false;
    if (btn) {
      btn.disabled = true;
      btn.textContent = "刷新中…";
    }
    renderDiagnosis();
  }
  try {
    const tasks = await api.listDiagnosis(30);
    if (seq !== state.diagnosisRequestSeq) return;
    state.diagnosisTasks = Array.isArray(tasks) ? tasks : [];
    state.diagnosisError = null;
    state.diagnosisLoadFailed = false;
    state.diagnosisLoaded = true;
    if (isOpsDiagnosisPane()) renderDiagnosis();
  } catch (error) {
    if (seq !== state.diagnosisRequestSeq) return;
    if (!silent) {
      state.diagnosisError = `诊断任务加载失败：${error?.message || "请稍后重试"}`;
      state.diagnosisLoadFailed = true;
      state.diagnosisLoaded = true;
      if (isOpsDiagnosisPane()) renderDiagnosis();
    }
  } finally {
    if (seq === state.diagnosisRequestSeq) {
      state.diagnosisLoading = false;
      if (btn) {
        btn.disabled = false;
        btn.textContent = "刷新列表";
      }
    }
  }
}

function renderDiagnosis() {
  const list = $("#diag-task-list");
  if (!list) return;
  const errorBox = $("#diag-error");
  if (errorBox) {
    const errorText = typeof state.diagnosisError === "string"
      ? state.diagnosisError
      : (state.diagnosisError?.message || "");
    if (errorText) {
      errorBox.hidden = false;
      errorBox.textContent = errorText;
    } else {
      errorBox.hidden = true;
      errorBox.textContent = "";
    }
  }
  const tasks = Array.isArray(state.diagnosisTasks) ? state.diagnosisTasks : [];
  const inflight = tasks.filter((task) => task.status === "PENDING" || task.status === "RUNNING").length;
  const badge = $("#diag-task-badge");
  if (badge) badge.textContent = inflight ? `${inflight} 进行中 / ${tasks.length} 条` : `${tasks.length} 条任务`;

  if (state.diagnosisLoading && !state.diagnosisLoaded) {
    list.innerHTML = `<div class="dash-empty">正在读取诊断任务…</div>`;
    return;
  }
  if (!tasks.length) {
    list.innerHTML = state.diagnosisLoadFailed
      ? `<div class="dash-empty">暂时无法读取诊断任务，请点击“刷新列表”重试。</div>`
      : `<div class="dash-empty">还没有诊断任务。填写关注点或直接提交，后台会收集最新指标，再交给 AI 深入分析。</div>`;
    return;
  }

  list.innerHTML = tasks.map((task, index) => {
    const status = String(task.status || "").toUpperCase();
    const meta = diagnosisStatusMeta(status);
    const running = status === "PENDING" || status === "RUNNING";
    const note = typeof task.note === "string" ? task.note.trim() : "";
    const fingerprint = typeof task.fingerprint === "string" ? task.fingerprint.trim() : "";
    const report = typeof task.report === "string" ? task.report.trim() : "";
    const errorText = typeof task.error === "string" ? task.error.trim() : "";
    const model = typeof task.model === "string" ? task.model.trim() : "";
    const feedbackButtons = (!running && task.taskId)
      ? `<div class="diag-feedback-row">
          <span>结果反馈</span>
          ${[["correct", "正确"], ["false_positive", "误报"], ["missed", "漏报"], ["wrong_root_cause", "根因不准"]]
            .map(([verdict, label]) => `<button type="button" class="diag-feedback-btn" data-task-id="${escapeHtml(task.taskId)}" data-diag-feedback="${verdict}">${label}</button>`)
            .join("")}
        </div>`
      : "";
    return `<article class="diag-task">
      <div class="diag-task-head">
        <div class="diag-task-main">
          <code class="diag-task-id">${escapeHtml(task.taskId || "—")}</code>
          <span class="dash-status-pill ${dashToneClass(meta.tone)}">${escapeHtml(meta.label)}</span>
          <span class="diag-task-trigger">${escapeHtml(diagnosisTriggerLabel(task.trigger))}</span>
        </div>
        <time class="diag-task-time">${escapeHtml(diagDateTime(task.createdAt))}</time>
      </div>
      ${note ? `<div class="diag-task-note"><b>关注点</b>${escapeHtml(note)}</div>` : ""}
      ${fingerprint ? `<div class="diag-task-fp">问题标识：${escapeHtml(fingerprint)}</div>` : ""}
      ${model ? `<div class="diag-task-fp">使用的模型：${escapeHtml(model)}</div>` : ""}
      ${running ? `<div class="diag-task-running">${status === "PENDING" ? "排队等待执行…" : "AI 正在分析，可能需要几分钟…"}</div>` : ""}
      ${errorText ? `<div class="diag-task-error">${escapeHtml(errorText)}</div>` : ""}
      ${report ? `<details class="diag-report"${index === 0 ? " open" : ""}>
        <summary>诊断报告</summary>
        <div class="diag-report-text md">${renderMarkdown(report)}</div>
      </details>` : ""}
      ${feedbackButtons}
    </article>`;
  }).join("");
}

async function sendDiagnosisFeedback(taskId, verdict, button) {
  if (!taskId || !verdict || button?.disabled) return;
  if (button) button.disabled = true;
  try {
    await api.submitDiagnosisFeedback(taskId, verdict);
    feedback("诊断反馈已记录");
    if (button) {
      button.parentElement?.querySelectorAll(".diag-feedback-btn").forEach((btn) => {
        btn.disabled = btn === button;
        btn.classList.toggle("is-active", btn === button);
      });
    }
  } catch (error) {
    if (button) button.disabled = false;
    feedback(`反馈失败：${error?.message || "请稍后重试"}`, "error");
  }
}

async function submitDiagnosisTask() {
  if (state.diagnosisSubmitting) return;
  const input = $("#diag-note");
  const note = String(input?.value || "").trim();
  state.diagnosisSubmitting = true;
  state.diagnosisError = null;
  const btn = $("#btn-diagnosis-submit");
  if (btn) {
    btn.disabled = true;
    btn.textContent = "提交中…";
  }
  renderDiagnosis();
  try {
    const task = await api.submitDiagnosis(note);
    if (input) input.value = "";
    feedback(`深度诊断已提交${task?.taskId ? `（任务编号 ${task.taskId}）` : ""}`);
    state.diagnosisLoaded = true;
    await loadDiagnosis({ force: true });
  } catch (error) {
    state.diagnosisError = `提交失败：${error?.message || "请稍后重试"}`;
    renderDiagnosis();
    feedback(`提交失败：${error?.message || "请稍后重试"}`, "error");
  } finally {
    state.diagnosisSubmitting = false;
    if (btn) {
      btn.disabled = false;
      btn.textContent = "提交诊断";
    }
  }
}

const CONVERSATION_GROUP_ORDER = ["ops", "rag", "cs", "chat"];
const CONVERSATION_MODE_RANK = new Map(CONVERSATION_GROUP_ORDER.map((mode, index) => [mode, index]));
const CONVERSATION_GROUP_PREVIEW = 3;
const CONVERSATION_GROUP_LABELS = {
  ops: "运维问答",
  rag: "知识库问答",
  cs: "智能客服",
  chat: "自由对话",
};

const conversationGroupLabel = (mode) => CONVERSATION_GROUP_LABELS[mode] || modeLabel(mode);

/** 分组顺序：当前会话所属类型置顶，其余按最近使用时间排序；搜索时按匹配结果的最近时间排 */
function orderedConversationModes(conversations) {
  const latestByMode = new Map();
  for (const conversation of conversations) {
    const stamp = Date.parse(conversation.updatedAt) || 0;
    latestByMode.set(conversation.mode, Math.max(latestByMode.get(conversation.mode) || 0, stamp));
  }
  const modeStamp = (mode) => Math.max(
    latestByMode.get(mode) || 0,
    state.conversationModeOrderFloors.get(mode) || 0,
  );
  const activeMode = isChatView() ? state.conversation?.mode : null;
  return [...latestByMode.keys()].sort((a, b) => {
    if (a === activeMode) return -1;
    if (b === activeMode) return 1;
    const diff = modeStamp(b) - modeStamp(a);
    if (diff !== 0) return diff;
    return (CONVERSATION_MODE_RANK.get(a) ?? 99) - (CONVERSATION_MODE_RANK.get(b) ?? 99);
  });
}

/** 点击会话时先本地把它顶到所属分组的第一条，服务端 touch 成功后用列表接口校正。 */
function promoteConversationInList(id) {
  const index = state.conversations.findIndex((conversation) => conversation.id === id);
  if (index <= 0) return;
  const [conversation] = state.conversations.splice(index, 1);
  conversation.updatedAt = new Date().toISOString();
  state.conversations.unshift(conversation);
}

/** 展开某个分组时收起其它分组，保持侧栏是“手风琴”形态，不会越开越长 */
function expandConversationGroup(mode) {
  const modes = new Set(CONVERSATION_GROUP_ORDER);
  for (const conversation of state.conversations) modes.add(conversation.mode);
  for (const other of modes) {
    if (other === mode) state.collapsedConversationModes.delete(other);
    else state.collapsedConversationModes.add(other);
  }
}

/** 首次加载只展开排第一的分组，其余默认折叠；用户后续手动折叠/展开优先 */
function initializeConversationGroupState() {
  if (state.conversationGroupsInitialized) return;
  const modes = orderedConversationModes(state.conversations);
  if (!modes.length) return;
  state.conversationGroupsInitialized = true;
  expandConversationGroup(modes[0]);
}

/** 侧栏分组列表：按类型分组、组内按最近更新排序；搜索时自动展开匹配项 */
function renderConversationList() {
  const box = $("#conv-list");
  if (!box) return;
  // syncTick 每 10 秒重建列表；若键盘焦点在某个会话项上，重建会把焦点打回 body。
  // 先记下焦点与滚动位置，渲染完按 data-id 还原（node 重排导致 DOM 引用必然失效）。
  const focused = box.contains(document.activeElement) ? document.activeElement : null;
  const focusedConvId = focused?.closest(".conv-item")?.dataset.id || "";
  const focusedGroupMode = focused?.classList.contains("conv-group-head") ? focused.dataset.mode : "";
  const scrollTop = box.scrollTop;
  const total = state.conversations.length;
  const query = state.conversationQuery.trim().toLowerCase();
  const clear = $("#conv-search-clear");
  if (clear) clear.hidden = !state.conversationQuery;

  box.innerHTML = state.conversationsError ? listErrorHtml("conversations", "对话列表") : "";
  if (!total) {
    $("#conv-count").textContent = "";
    if (!state.conversationsError) {
      box.innerHTML += '<p class="empty-note">还没有对话。选上面的方式开始。</p>';
    }
    return;
  }
  initializeConversationGroupState();

  const filtered = query
    ? state.conversations.filter((conversation) => {
      const title = conversation.title || defaultTitle(conversation.mode);
      return `${title} ${modeLabel(conversation.mode)} ${conversationGroupLabel(conversation.mode)}`.toLowerCase().includes(query);
    })
    : state.conversations;
  $("#conv-count").textContent = query ? `${filtered.length}/${total}` : String(total);
  if (!filtered.length) {
    box.innerHTML += `<p class="empty-note">没有找到和“${escapeHtml(state.conversationQuery.trim())}”匹配的对话。</p>`;
    return;
  }

  const activeMode = isChatView() ? state.conversation?.mode : null;
  for (const mode of orderedConversationModes(filtered)) {
    const groupItems = filtered.filter((conversation) => conversation.mode === mode);
    if (!groupItems.length) continue;
    // 搜索时强制展开，保证匹配项都能看到；清空搜索后恢复用户此前的折叠状态
    const collapsed = !query && state.collapsedConversationModes.has(mode);
    const showAll = Boolean(query) || state.expandedConversationModes.has(mode);
    const visible = showAll ? groupItems : groupItems.slice(0, CONVERSATION_GROUP_PREVIEW);

    const group = document.createElement("div");
    group.className = `conv-group${collapsed ? " is-collapsed" : ""}${mode === activeMode ? " is-active" : ""}`;
    group.dataset.mode = mode;
    group.innerHTML = `
      <button type="button" class="conv-group-head" data-action="toggle-group" data-mode="${mode}"
        aria-expanded="${collapsed ? "false" : "true"}" title="${collapsed ? "展开" : "收起"}${conversationGroupLabel(mode)}">
        <span class="conv-group-dot mode-${mode}" aria-hidden="true"></span>
        <span class="conv-group-name">${conversationGroupLabel(mode)}</span>
        <span class="conv-group-count">${groupItems.length}</span>
        <svg class="conv-group-chevron" viewBox="0 0 24 24" aria-hidden="true"><path d="M6 9l6 6 6-6"/></svg>
      </button>
      <div class="conv-group-body"></div>`;

    const body = group.querySelector(".conv-group-body");
    if (!collapsed) {
      for (const conversation of visible) {
        const item = document.createElement("div");
        item.className = `conv-item${conversation.id === state.conversation?.id && isChatView() ? " is-current" : ""}`;
        item.dataset.id = conversation.id;
        item.tabIndex = 0;
        item.setAttribute("role", "button");
        const title = conversation.title || defaultTitle(conversation.mode);
        item.innerHTML = `
          <div class="conv-main">
            <span class="conv-title">${escapeHtml(title)}</span>
            <span class="conv-meta">${conversation.messageCount} 条 · ${relativeTime(conversation.updatedAt)}</span>
          </div>
          ${conversation.generating ? '<span class="pulse-dot" title="生成中"></span>' : ""}
          <button type="button" class="conv-del" data-action="delete" data-id="${escapeHtml(conversation.id)}" aria-label="删除对话：${escapeHtml(title)}">×</button>`;
        body.append(item);
      }
      if (!showAll && groupItems.length > CONVERSATION_GROUP_PREVIEW) {
        const more = document.createElement("button");
        more.type = "button";
        more.className = "conv-group-more";
        more.dataset.action = "expand-group";
        more.dataset.mode = mode;
        more.textContent = `显示全部 ${groupItems.length} 条`;
        body.append(more);
      }
    }
    box.append(group);
  }

  if (focused) {
    const target = focusedConvId
      ? box.querySelector(`.conv-item[data-id="${CSS.escape(focusedConvId)}"]`)
      : focusedGroupMode
        ? box.querySelector(`.conv-group-head[data-mode="${CSS.escape(focusedGroupMode)}"]`)
        : null;
    target?.focus({ preventScroll: true });
  }
  box.scrollTop = scrollTop;
}

function onConversationListClick(event) {
  if (event.target.closest('[data-action="retry-conversations"]')) {
    loadConversations();
    return;
  }
  const groupToggle = event.target.closest('[data-action="toggle-group"]');
  if (groupToggle) {
    if (state.conversationQuery.trim()) return;
    const mode = groupToggle.dataset.mode;
    if (state.collapsedConversationModes.has(mode)) expandConversationGroup(mode);
    else state.collapsedConversationModes.add(mode);
    renderConversationList();
    return;
  }
  const groupMore = event.target.closest('[data-action="expand-group"]');
  if (groupMore) {
    state.expandedConversationModes.add(groupMore.dataset.mode);
    renderConversationList();
    return;
  }
  const del = event.target.closest("[data-action='delete']");
  if (del) {
    event.preventDefault();
    event.stopPropagation();
    deleteConversation(del.dataset.id);
    return;
  }
  const item = event.target.closest(".conv-item");
  if (item) openConversation(item.dataset.id);
}


// ---------------------------------------------------------------- 会话生命周期

async function startNew(mode) {
  if (!CONVERSATION_GROUP_LABELS[mode]) return;
  if (state.creatingConversation) {
    toast("正在创建会话，请稍候");
    return;
  }
  state.creatingConversation = true;
  try {
    // 新会话统一显式从快通道开始；深度推理在聊天页输入区切换，避免回首页重开丢上下文。
    const created = await api.createConversation({ mode, deep: false });
    await loadConversations();
    await openConversation(created.id);
  } catch (error) {
    handleApiError(error);
  } finally {
    state.creatingConversation = false;
  }
}

async function openConversation(id) {
  closeStream();
  // 打开会话也算一次“最近使用”：先发 touch，再本地置顶，避免等网络回来才换位。
  const touchRequest = api.touchConversation(id).then(() => true).catch(() => false);
  try {
    const conversation = await api.getConversation(id);
    if (!conversation || !CONVERSATION_GROUP_LABELS[conversation.mode]) {
      toast("会话不存在或类型不受支持，请从工作台重新开始");
      showHome();
      return;
    }
    state.conversation = conversation;
    promoteConversationInList(id);
    // 打开具体对话时回到“完整列表”：清空搜索并展开所属分组，避免新会话被旧筛选/折叠藏住
    if (state.conversationQuery) {
      state.conversationQuery = "";
      const search = $("#conv-search");
      if (search) search.value = "";
    }
    expandConversationGroup(conversation.mode);
    state.viewingHome = false;
    state.viewingDashboard = false;
    state.opsPane = "chat";
    state.readIds = new Set();
    state.startedTts = new Set();
    state.noAutoRead = new Set();
    state.openReasoning = new Set();
    state.lastConversationStamp = stampOf(conversation);
    for (const message of conversation.messages) {
      if (message.role === "assistant" && message.finish !== "streaming") state.readIds.add(message.id);
    }
    toggleView();
    updateHeader();
    renderConversationList();
    const convList = $("#conv-list");
    if (convList) convList.scrollTop = 0;
    renderMessages(true);
    updateComposer();
    updateTtsButton();
    closeSidebar();
    // touch 成功后重新拉取列表，让服务端 updatedAt 与本地顺序对齐；失败保留本地置顶。
    touchRequest.then((ok) => { if (ok) loadConversations(); });
    if (conversation.generating) {
      const target = lastAssistant(conversation.messages);
      if (target) {
        state.noAutoRead.add(target.id); // 续看时从头朗读会很突兀
        state.streamingId = target.id;
        openStream();
      }
    }
  } catch (error) {
    handleApiError(error);
  }
}

/** 会话 404：按后端契约静默回到新对话，避免用户卡在死会话里每 10 秒重试 404 */
function handleConversationGone() {
  state.conversation = null;
  state.lastConversationStamp = "";
  closeStream();
  showHome();
  toast("对话不存在或已被清理，已回到新对话");
}

function showHome() {
  state.viewingHome = true;
  state.viewingDashboard = false;
  state.opsPane = "chat";
  toggleView();
  updateHeader();
  updateComposer();
  updateHomeStats();
  refreshDashboardTeaser();
  // 生成中的流保持打开：让朗读与进度继续，返回时无需重连
  loadConversations();
}

/** 数据实时看板：所有指标来自后台巡检遥测缓存，页面轮询只读内存，不额外打 Prometheus */
function showDashboard() {
  state.viewingHome = false;
  state.viewingDashboard = true;
  state.opsPane = "chat";
  toggleView();
  updateHeader();
  updateComposer();
  closeSidebar();
  if (!state.dashboardData) {
    renderDashboardPlaceholders("正在读取巡检数据…");
    renderDashboardHealth(state.dashboardHealthData);
  }
  loadDashboard({ force: true });
  loadDashboardHealth(true);
}

/** 看板“深度诊断 →”快捷入口：复用最近 OPS 会话，没有则新建，然后切到运维问答的深度诊断面板 */
async function openDiagnosisFromDashboard() {
  if (state.creatingConversation) return;
  const existing = state.conversations.find((item) => item.mode === "ops");
  if (existing) {
    await openConversation(existing.id);
  } else {
    await startNew("ops");
  }
  if (state.conversation?.mode === "ops") {
    showOpsPane("diagnosis");
  }
}

/** 在 OPS 运维问答内切换“实时问答 / 深度诊断”；深度诊断不再占用一级导航 */
function showOpsPane(pane) {
  if (!isOpsConversation()) return;
  const next = pane === "diagnosis" ? "diagnosis" : "chat";
  state.opsPane = next;
  syncOpsWorkspacePane();
  updateHeader();
  if (next === "diagnosis") {
    renderDiagnosis();
    loadDiagnosis({ force: true });
  } else {
    updateComposer();
    updateJumpButton();
  }
}

async function deleteConversation(id) {
  const conversation = state.conversations.find((item) => item.id === id);
  const title = conversation?.title || (conversation ? defaultTitle(conversation.mode) : "");
  const messageCount = Number(conversation?.messageCount) || 0;
  const mode = conversation?.mode || "";
  const ok = await confirmAction({
    title: "删除对话",
    message: `确定删除${title ? `「${title}」` : "这条对话"}？${messageCount ? `该对话有 ${messageCount} 条消息，` : ""}删除后不可恢复。`,
    okLabel: "删除",
  });
  if (!ok) return;
  const modeStamp = mode
    ? Math.max(
      state.conversationModeOrderFloors.get(mode) || 0,
      ...state.conversations
        .filter((item) => item.mode === mode)
        .map((item) => Date.parse(item.updatedAt) || 0),
    )
    : 0;
  try {
    await api.deleteConversation(id);
    if (mode) {
      // 固定该分类删除前的最近时间，保证它不会因为刚删掉最新对话而掉到列表最后
      state.conversationModeOrderFloors.set(mode, modeStamp);
      expandConversationGroup(mode);
    }
    if (state.conversation?.id === id) {
      state.conversation = null;
      closeStream();
      showHome();
    }
    await loadConversations();
    feedback("对话已删除");
  } catch (error) {
    handleApiError(error);
  }
}

// ---------------------------------------------------------------- 发送与流式

async function submitMessage(raw) {
  const text = String(raw ?? $("#input").value ?? "").trim();
  if (!text) return;
  if (!state.conversation) return;
  if (state.sending) return;
  if (state.streamingId) {
    feedback("正在生成回复，请先停止或等它完成", "error");
    return;
  }

  state.sending = true;
  $("#input").value = "";
  autoGrow();
  updateComposer();

  const optimistic = {
    id: `tmp-${Date.now()}`,
    role: "user",
    content: text,
    finish: "stop",
    createdAt: new Date().toISOString(),
  };
  state.conversation.messages.push(optimistic);
  renderMessages(true);

  try {
    const created = await api.sendMessage(state.conversation.id, text);
    state.streamingId = created.messageId;
    // 重新拉取：乐观消息替换为服务端真实消息，并拿到助手占位
    const fresh = await api.getConversation(state.conversation.id);
    state.conversation = fresh;
    state.lastConversationStamp = stampOf(fresh);
    for (const message of fresh.messages) {
      if (message.role === "assistant" && message.finish !== "streaming") state.readIds.add(message.id);
    }
    renderMessages(true);
    updateHeader();
    updateComposer();
    openStream();
    loadConversations();
  } catch (error) {
    handleApiError(error);
    if (state.streamingId && !state.eventSource) {
      // 发送已成功，只是随后的刷新失败：补上 SSE 订阅，否则 streamingId 有值却没有流，
      // syncTick 又会因 streamingId 跳过同步，界面永远停在"生成中"
      openStream();
    } else if (!$("#input").value) {
      $("#input").value = text;
      autoGrow();
    }
    await reloadConversation();
  } finally {
    state.sending = false;
    updateComposer();
  }
}

function openStream() {
  // 所有调用方都是"先设 streamingId 再开流"；closeStream() 会无条件清空它，
  // 若原样调用，在 SSE meta 到达前发送锁失效、停止按钮消失，快速二次发送会撞 409。
  const keepStreamingId = state.streamingId;
  closeStream();
  state.streamingId = keepStreamingId;
  if (!state.conversation) return;
  const source = new EventSource(streamUrl(state.conversation.id));
  state.eventSource = source;
  state.streamErrors = 0;
  let finished = false;

  const close = () => {
    if (finished) return;
    finished = true;
    if (state.eventSource === source) {
      state.eventSource = null;
      state.streamingId = null;
    }
    try { source.close(); } catch { /* ignore */ }
    updateComposer();
  };

  source.addEventListener("meta", (event) => {
    let meta;
    try { meta = JSON.parse(event.data); } catch { return; }
    state.streamingId = meta.messageId || state.streamingId;
    if (typeof meta.deep === "boolean" && state.conversation) {
      state.conversation.deep = meta.deep;
      updateHeader();
      updateDeepToggle();
    }
    updateYieldBadge(meta);
    updateComposer();
  });

  source.addEventListener("snapshot", (event) => {
    let snapshot;
    try { snapshot = JSON.parse(event.data); } catch { return; }
    applySnapshot(snapshot);
    if (snapshot.finish !== "streaming") {
      close();
      finishStream(snapshot.messageId);
    }
  });

  source.addEventListener("idle", () => {
    close();
    reloadConversation();
    loadConversations();
  });

  source.addEventListener("error", (event) => {
    if (event && typeof event.data === "string" && event.data) {
      try { feedback(JSON.parse(event.data).message || "实时连接失败，请重试", "error"); } catch { feedback("实时连接失败，请重试", "error"); }
      close();
      reloadConversation();
      return;
    }
    state.streamErrors += 1;
    if (state.streamErrors > 2 || source.readyState === EventSource.CLOSED) {
      close();
      feedback("连接中断，已保留已生成的内容，请重新发送", "error");
      reloadConversation();
    }
  });
}

function closeStream() {
  if (state.eventSource) {
    try { state.eventSource.close(); } catch { /* ignore */ }
    state.eventSource = null;
  }
  state.streamingId = null;
}

function applySnapshot(snapshot) {
  if (!state.conversation) return;
  const messages = state.conversation.messages || (state.conversation.messages = []);
  let message = messages.find((item) => item.id === snapshot.messageId);
  if (!message) {
    message = {
      id: snapshot.messageId,
      role: "assistant",
      content: "",
      finish: "streaming",
      createdAt: new Date().toISOString(),
    };
    messages.push(message);
    renderMessages(false);
  }
  message.content = snapshot.content || "";
  message.reasoning = snapshot.reasoning || null;
  message.finish = snapshot.finish || "streaming";
  message.error = snapshot.error || null;
  message.sources = snapshot.sources || null;
  message.retrievalMiss = Boolean(snapshot.retrievalMiss);
  message.stats = snapshot.stats || null;

  const el = state.messageEls.get(message.id);
  if (el) renderMessageContent(el, message);
  else renderMessages(false);

  feedTts(message);
  if (state.stickToBottom) scrollToBottom(false);
}

async function finishStream(messageId) {
  state.streamingId = null;
  state.readIds.add(messageId);
  updateComposer();
  await reloadConversation();
  loadConversations();
}

async function stopGeneration() {
  if (!state.conversation || state.stopping) return;
  state.stopping = true;
  const button = $("#btn-stop");
  if (button) { button.disabled = true; button.setAttribute("aria-label", "正在停止生成"); }
  try {
    await api.stop(state.conversation.id);
    $("#live-status").textContent = "正在停止…";
  } catch (error) {
    handleApiError(error);
  } finally {
    state.stopping = false;
    if (button) { button.disabled = false; button.setAttribute("aria-label", "停止生成"); }
  }
}

async function regenerate() {
  if (!state.conversation || state.streamingId) return;
  try {
    const created = await api.regenerate(state.conversation.id);
    state.streamingId = created.messageId;
    const fresh = await api.getConversation(state.conversation.id);
    state.conversation = fresh;
    state.noAutoRead.delete(created.messageId);
    for (const message of fresh.messages) {
      if (message.role === "assistant" && message.finish !== "streaming") state.readIds.add(message.id);
    }
    renderMessages(true);
    updateHeader();
    updateComposer();
    openStream();
  } catch (error) {
    if (error instanceof ApiError && error.code === 404) {
      handleConversationGone();
      return;
    }
    handleApiError(error);
    if (state.streamingId && !state.eventSource) openStream();
    await reloadConversation();
  }
}

async function editMessage(messageId) {
  if (!state.conversation) return;
  if (state.streamingId) {
    feedback("先停止当前生成，再编辑消息", "error");
    return;
  }
  const message = state.conversation.messages.find((item) => item.id === messageId);
  if (!message) return;
  const ok = await confirmAction({
    title: "编辑并重发",
    message: "编辑并从这条消息重新发送会移除它之后的对话记录，确定继续？",
    okLabel: "继续编辑",
    danger: false,
  });
  if (!ok) return;
  try {
    await api.truncateFrom(state.conversation.id, messageId);
    await reloadConversation();
    $("#input").value = message.content;
    autoGrow();
    syncSendButton();
    $("#input").focus();
    feedback("已退回该条消息，修改后重新发送");
  } catch (error) {
    if (error instanceof ApiError && error.code === 404) {
      handleConversationGone();
      return;
    }
    handleApiError(error);
  }
}

async function reloadConversation() {
  if (!state.conversation) return;
  try {
    const fresh = await api.getConversation(state.conversation.id);
    state.conversation = fresh;
    state.lastConversationStamp = stampOf(fresh);
    renderMessages(false);
    updateHeader();
    updateComposer();
  } catch (error) {
    if (error instanceof ApiError && error.code === 404) {
      handleConversationGone();
      return;
    }
    handleApiError(error);
  }
}

async function syncTick() {
  if (document.visibilityState !== "visible") return;
  if (state.viewingDashboard) {
    loadDashboard({ silent: true });
    loadDashboardHealth(false);
    return;
  }
  if (isOpsDiagnosisPane()) {
    if (diagnosisHasInflight()) loadDiagnosis({ silent: true });
    return;
  }
  if (state.sending || state.streamingId) return;
  if (state.viewingHome) {
    refreshDashboardTeaser();
  }
  if (isChatView() && state.conversation) {
    try {
      const fresh = await api.getConversation(state.conversation.id);
      if (stampOf(fresh) !== state.lastConversationStamp || fresh.generating) {
        state.conversation = fresh;
        state.lastConversationStamp = stampOf(fresh);
        renderMessages(false);
        updateHeader();
        updateComposer();
        if (fresh.generating) {
          const target = lastAssistant(fresh.messages);
          if (target) {
            state.noAutoRead.add(target.id);
            state.streamingId = target.id;
            openStream();
          }
        }
      }
    } catch (error) {
      if (error instanceof ApiError && error.code === 404) {
        handleConversationGone();
        return;
      }
      /* 其它错误下次再试 */
    }
  }
  loadConversations();
  // 助手头像不再轮询：版本变化由 /api/chat/assets/stream 推送；仅在重连 hello 时对账。
}

/** 资产失效流：助手头像版本变化通过这条长连接推送，只推版本号。 */
function startAssetStream() {
  if (assetEventSource) return;
  const source = new EventSource(assetStreamUrl());
  assetEventSource = source;

  source.addEventListener("hello", (event) => {
    let hello = null;
    try { hello = JSON.parse(event.data || "{}"); } catch { /* 忽略坏帧 */ }
    const revision = typeof hello?.revision === "number" ? hello.revision : null;
    if (assetStreamEverConnected && revision !== null && revision !== assetStreamLastRevision) {
      // 断线期间可能错过事件：只有全局 revision 变了才重新对账一次助手头像，
      // 网络抖动导致的重连不会重复下载。
      loadAssistantAvatars();
    }
    if (revision !== null) assetStreamLastRevision = revision;
    assetStreamEverConnected = true;
  });

  source.addEventListener("asset", (event) => {
    let change = null;
    try { change = JSON.parse(event.data || "{}"); } catch { return; }
    handleAssetChange(change);
  });

  source.onerror = () => {
    // 浏览器会自动重连；只有在它彻底 CLOSED 时才由我们补一个连接
    if (source.readyState === EventSource.CLOSED) {
      assetEventSource = null;
      window.setTimeout(ensureAssetStream, 2000);
    }
  };
}

function restartAssetStream() {
  if (assetEventSource) {
    assetEventSource.close();
    assetEventSource = null;
  }
  startAssetStream();
}

function ensureAssetStream() {
  if (!assetEventSource || assetEventSource.readyState === EventSource.CLOSED) startAssetStream();
}

function handleAssetChange(change) {
  if (!change || !change.ownerType) return;
  if (typeof change.revision === "number") {
    if (change.revision <= assetStreamLastRevision) return;
    assetStreamLastRevision = change.revision;
  }
  if (change.ownerType === "profile" && change.slot === "avatar") {
    const match = /^assistant-(rag|chat|ops|cs)$/.exec(String(change.ownerId || ""));
    if (!match) return;
    const mode = match[1];
    if (change.deleted) handleAssistantAvatarDeleted(mode);
    else applyAssistantAvatarVersion(mode, change.version).catch(() => {
      // 网络失败保留旧图，下次重连/设置保存会对账
    });
    return;
  }
}

// ---------------------------------------------------------------- 消息渲染

// 按钮栏不再用 JS 写死宽度：短气泡（如"你好。"）会把按钮挤成竖排。
// 现在由 CSS 的 width:fit-content + flex-wrap:nowrap 保持一行，靠 flex 对齐贴气泡边。

function renderMessages(forceScroll) {
  const box = $("#messages");
  if (!box) return;
  const messages = state.conversation?.messages || [];

  if (!messages.length) {
    box.innerHTML = "";
    state.messageEls.clear();
    box.append(buildEmptyState());
  } else {
    const empty = box.querySelector(".empty-chat");
    if (empty) empty.remove();
    // 增量复用已有 article：每次 send/打开会话都重建整棵消息树会让所有 .msg
    // 重放入场动画（闪动），也会把用户正在操作的复制/朗读/停止按钮换掉（丢焦点）。
    // 只有本次新增的消息打 is-new，旧节点保持不动。
    const keep = new Set();
    for (const message of messages) {
      let el = state.messageEls.get(message.id);
      const isNew = !el;
      if (isNew) {
        el = document.createElement("article");
        el.dataset.id = message.id;
        el.dataset.role = message.role;
        state.messageEls.set(message.id, el);
      }
      el.className = `msg ${message.role === "user" ? "user" : "ai"}${isNew ? " is-new" : ""}`;
      renderMessageContent(el, message);
      // append 对已存在节点等于移动到正确位置，不会触发重新创建
      box.append(el);
      keep.add(message.id);
    }
    for (const [id, el] of state.messageEls) {
      if (!keep.has(id)) {
        el.remove();
        state.messageEls.delete(id);
      }
    }
  }
  refreshReadButtons();
  if (forceScroll || state.stickToBottom) scrollToBottom(true);
  updateJumpButton();
}

function buildEmptyState() {
  const wrap = document.createElement("div");
  wrap.className = "empty-chat";
  const mode = state.conversation?.mode || "chat";
  const titles = {
    rag: ["想查哪份资料？", "只依据你导入的资料回答，并在下面标出来源；找不到答案时会直接告诉你。"],
    chat: ["今天想聊点什么？", "通用助手；需要更严谨的分析时，可在输入区左下角开启“深度推理”。"],
    ops: ["遇到什么故障了？", "直接询问实时监控指标，AI 会自动查询数据；遇到复杂故障，可切到顶部的“深度诊断”。"],
    cs: ["有什么使用问题？", "依据客服知识库解答产品和售后问题，找不到答案时会建议转人工。"],
  };
  const [title, hint] = titles[mode] || titles.chat;
  const chips = mode === "rag"
    ? ["公司的报销政策是什么？", "年假有多少天，什么时候必须休完？"]
    : mode === "ops"
      ? ["过去 1 分钟 QPS 是多少？", "当前 CPU 和内存使用率怎么样？"]
      : mode === "cs"
        ? ["怎么新建知识库问答？", "深度推理在哪里开启？", "怎么设置访问令牌？"]
        : ["写一封简短的会议邀请邮件", "给我三个提高代码可读性的建议"];
  const badge = mode === "rag" ? "知" : mode === "ops" ? "运" : mode === "cs" ? "客" : "聊";
  wrap.innerHTML = `
    <div class="empty-chat-icon" aria-hidden="true">${badge}</div>
    <h3>${escapeHtml(title)}</h3>
    <p>${escapeHtml(hint)}</p>
    <div class="prompt-chips">
      ${chips.map((chip) => `<button type="button" class="prompt-chip" data-prompt="${escapeHtml(chip)}">${escapeHtml(chip)}</button>`).join("")}
    </div>`;
  return wrap;
}

function renderMessageContent(el, message) {
  const isUser = message.role === "user";
  el.classList.toggle("streaming", message.finish === "streaming");
  el.classList.toggle("error", message.finish === "error");
  const mode = state.conversation?.mode || "chat";
  const name = assistantName(mode);
  const content = message.content || "";
  const displayContent = isUser ? content : displayMessageContent(message);

  const parts = [];
  if (!isUser) {
    parts.push(`<div class="msg-head">
      <span class="avatar assistant-avatar" aria-hidden="true">${escapeHtml(name.trim().slice(0, 1))}</span>
      <span class="msg-name">${escapeHtml(name)}</span>
      ${message.model ? `<span class="msg-model">${escapeHtml(message.model)}</span>` : ""}
    </div>`);
  }

  if (message.error) {
    parts.push(`<div class="error-box"><strong>生成失败</strong><span>${escapeHtml(message.error)}</span></div>`);
  }

  // 思考过程先于回答正文；流式阶段正文为空时不再放“三个点”占位气泡。
  if (!isUser && message.reasoning && settings.showReasoning) {
    const open = state.openReasoning.has(message.id) ? " open" : "";
    parts.push(`<details class="reasoning"${open}><summary>思考过程</summary><div class="reasoning-body">${nl2br(message.reasoning)}</div></details>`);
  }

  if (isUser) {
    parts.push(`<div class="bubble user-bubble">${nl2br(content)}</div>`);
  } else if (displayContent.trim()) {
    parts.push(`<div class="bubble md">${renderMarkdown(displayContent)}</div>`);
  }

  const uniqueMessageSources = uniqueSources(message.sources);
  if (!isUser && uniqueMessageSources.length) {
    parts.push(`<div class="sources"><span class="source-label">来源：</span>${uniqueMessageSources.map((source) => `<span class="source-chip">${escapeHtml(source)}</span>`).join("")}</div>`);
  }

  if (!isUser && message.finish === "length") {
    parts.push('<div class="warn-box">回答达到长度上限被截断，可以点“重新生成”或继续追问。</div>');
  }
  if (!isUser && message.finish === "cancelled") {
    parts.push('<div class="warn-box">已停止生成，保留已输出内容。</div>');
  }

  // 正文与操作区分开：流式快照每 250ms 只重写 .msg-body，操作按钮节点保持稳定。
  let body = el.querySelector(".msg-body");
  if (!body) {
    body = document.createElement("div");
    body.className = "msg-body";
    el.append(body);
  }
  body.innerHTML = parts.join("");

  const actionsHtml = buildActions(message, isUser, displayContent);
  let actions = el.querySelector(".msg-actions");
  if (!actions || actions.dataset.signature !== actionsHtml) {
    if (actions) actions.remove();
    el.insertAdjacentHTML("beforeend", actionsHtml);
    actions = el.querySelector(".msg-actions");
    if (actions) actions.dataset.signature = actionsHtml;
  }
  refreshReadButtons(el);
  hydrateAssistantAvatar(el.querySelector(".assistant-avatar"), mode);
}

/**
 * RAG 的来源由下方 source-chip 统一展示；模型偶尔仍会按提示词在正文末尾写“来源：xxx”。
 * 这里只在确有来源元数据时剥掉末尾来源行，避免正文和来源芯片重复。
 */
function displayMessageContent(message) {
  const content = message.content || "";
  const sourcesInBody = state.conversation?.mode === "rag" || state.conversation?.mode === "cs";
  if (message.role === "user" || !sourcesInBody || !message.sources?.length) return content;
  return stripTrailingSourceLine(content);
}

function stripTrailingSourceLine(text) {
  if (!text) return "";
  const lines = text.replace(/\r\n/g, "\n").split("\n");
  const isSourceLine = (line) => /^[\s>*_`~\-]*来源\s*[：:]\s*/.test(line);
  let end = lines.length;
  while (end > 0) {
    while (end > 0 && !lines[end - 1].trim()) end--;
    if (end > 0 && isSourceLine(lines[end - 1])) {
      end--;
      continue;
    }
    break;
  }
  return lines.slice(0, end).join("\n").trimEnd();
}

/** 来源数组去重后展示，避免后端重复下发同一来源时出现两个相同 chip。 */
function uniqueSources(sources) {
  return [...new Set((sources || []).map((source) => String(source).trim()).filter(Boolean))];
}



/** 流式/终态快照 → 朗读：生成中先占位再逐句喂，终态收尾；历史消息不自动补读 */
function feedTts(message) {
  if (!message || message.role !== "assistant") return;
  const enabled = settings.ttsEnabled && settings.autoRead;
  const content = message.content || "";
  if (message.finish === "streaming") {
    if (enabled && content && !state.noAutoRead.has(message.id) && !state.startedTts.has(message.id)) {
      if (tts.begin(message.id)) state.startedTts.add(message.id);
    }
    if (state.startedTts.has(message.id)) tts.feed(content, message.id);
    return;
  }
  if (state.startedTts.has(message.id)) {
    tts.flush(content, message.id);
    state.startedTts.delete(message.id);
    return;
  }
  if (enabled && content && !state.noAutoRead.has(message.id) && !state.readIds.has(message.id)) {
    state.readIds.add(message.id);
    tts.speak(content, message.id);
  }
}


function buildActions(message, isUser, displayContent = message.content || "") {
  const actions = [];
  if (isUser) {
    actions.push(`<button type="button" class="msg-action" data-act="copy" data-id="${escapeHtml(message.id)}">复制</button>`);
    if (message.finish !== "streaming" && !message.id.startsWith("tmp-")) {
      actions.push(`<button type="button" class="msg-action" data-act="edit" data-id="${escapeHtml(message.id)}">编辑重发</button>`);
    }
    return `<div class="msg-actions">${actions.join("")}</div>`;
  }
  if (displayContent.trim()) {
    actions.push(`<button type="button" class="msg-action" data-act="copy" data-id="${escapeHtml(message.id)}">复制</button>`);
    actions.push(`<button type="button" class="msg-action" data-act="read" data-id="${escapeHtml(message.id)}">朗读</button>`);
  }
  const messages = state.conversation?.messages || [];
  const last = lastAssistant(messages);
  // 没有可依据的用户消息时不提供重新生成（服务端会直接 400）
  if (last && last.id === message.id && message.finish !== "streaming"
      && messages.some((item) => item.role === "user")) {
    actions.push(`<button type="button" class="msg-action" data-act="regenerate" data-id="${escapeHtml(message.id)}">重新生成</button>`);
  }
  return `<div class="msg-actions">${actions.join("")}</div>`;
}

function onMessageClick(event) {
  const chip = event.target.closest(".prompt-chip");
  if (chip) {
    submitMessage(chip.dataset.prompt || chip.textContent);
    return;
  }
  const summary = event.target.closest(".reasoning summary");
  if (summary) {
    const el = summary.closest(".msg");
    if (el) {
      const id = el.dataset.id;
      if (state.openReasoning.has(id)) state.openReasoning.delete(id);
      else state.openReasoning.add(id);
    }
    return;
  }
  const button = event.target.closest("[data-act]");
  if (!button) return;
  const id = button.dataset.id;
  const message = state.conversation?.messages.find((item) => item.id === id);
  if (!message) return;
  const action = button.dataset.act;
  const displayContent = displayMessageContent(message);
  if (action === "copy") {
    copyText(displayContent, button);
  } else if (action === "read") {
    if (tts.isSpeaking(id)) tts.stop();
    else {
      tts.unlock();
      tts.speak(displayContent, id, { ignoreMute: true });
    }
    refreshReadButtons();
  } else if (action === "edit") {
    editMessage(id);
  } else if (action === "regenerate") {
    regenerate();
  }
}


// ---------------------------------------------------------------- 顶栏 / 输入区

function toggleView() {
  const chat = isChatView();
  $("#view-home").hidden = !state.viewingHome;
  $("#view-dashboard").hidden = !state.viewingDashboard;
  $("#view-chat").hidden = !chat;
  $("#main-content")?.classList.toggle("chat-mode", chat);
  syncOpsWorkspacePane();
  const back = $("#btn-back");
  if (back) back.hidden = state.viewingHome || state.viewingDashboard;
  toggleSidebarNavState($("#btn-home"), state.viewingHome);
  toggleSidebarNavState($("#btn-dashboard"), state.viewingDashboard);
  positionToastStack();
}

function toggleSidebarNavState(el, active) {
  if (!el) return;
  el.classList.toggle("is-active", active);
  if (active) el.setAttribute("aria-current", "page");
  else el.removeAttribute("aria-current");
}


function readSidebarCollapsedPreference() {
  try {
    return localStorage.getItem(SIDEBAR_COLLAPSED_KEY) === "1";
  } catch {
    return false;
  }
}

function saveSidebarCollapsedPreference(collapsed) {
  try { localStorage.setItem(SIDEBAR_COLLAPSED_KEY, collapsed ? "1" : "0"); } catch { /* 隐私模式忽略 */ }
}

function isDesktopSidebarViewport() {
  return window.matchMedia("(min-width: 901px)").matches;
}

/** 桌面侧栏只在 >900px 真正收起；手机上保存的状态不参与布局。 */
function setSidebarCollapsed(collapsed, persist = false, focus = true) {
  const active = Boolean(collapsed);
  document.body.classList.toggle("sidebar-collapsed", active);
  if (active) closeSidebar();
  // 鼠标收起时侧栏里的按钮会被隐藏；把焦点留在上面会导致 Tab 顺序悬空，
  // 也会被 F11 提升成 :focus-visible。键盘收起走 focus=true 分支，不受影响。
  if (active && !focus) {
    const current = document.activeElement;
    if (current instanceof HTMLElement && current.closest(".sidebar")) current.blur();
  }
  if (persist) saveSidebarCollapsedPreference(active);
  updateSidebarMenuLabel();
  if (focus && isDesktopSidebarViewport()) {
    requestAnimationFrame(() => {
      if (active) $("#btn-menu")?.focus({ preventScroll: true });
      else $("#btn-home")?.focus({ preventScroll: true });
    });
  }
}

function updateSidebarMenuLabel() {
  const button = $("#btn-menu");
  if (!button) return;
  const open = document.body.classList.contains("sidebar-open");
  const collapsed = document.body.classList.contains("sidebar-collapsed");
  const label = open ? "关闭侧栏" : collapsed ? "展开侧栏" : "打开侧栏";
  button.setAttribute("aria-label", label);
  button.title = label;
}

/** 展开时显示在名称后的「开/关」：与 aria-pressed 同步 */
function setPillStateText(button, active) {
  const text = button.querySelector(".pill-state-text");
  if (text) text.textContent = active ? "开" : "关";
}

function updateHeader() {
  const conversation = state.conversation;
  if (state.viewingDashboard) {
    $("#chat-title").textContent = "实时监控";
    $("#chat-subtitle").textContent = "每分钟巡检 · 核心指标与事件";
    updateYieldBadge({ inspectionRunning: false, yielding: false });
    return;
  }
  if (!conversation || state.viewingHome) {
    $("#chat-title").textContent = "工作台首页";
    $("#chat-subtitle").textContent = "智能运维与知识服务控制台";
    updateYieldBadge({ inspectionRunning: false, yielding: false });
    return;
  }
  if (conversation.mode === "ops" && state.opsPane === "diagnosis") {
    $("#chat-title").textContent = "运维问答";
    $("#chat-subtitle").textContent = "收集最新指标 · AI 深入分析";
    updateYieldBadge({ inspectionRunning: false, yielding: false });
    return;
  }
  $("#chat-title").textContent = conversation.mode === "rag" ? "知识库问答"
    : conversation.mode === "ops" ? "运维问答"
      : conversation.mode === "cs" ? "智能客服" : "自由对话";
  const channel = conversation.mode === "ops" ? "实时指标"
    : conversation.mode === "cs" ? "智能应答"
      : conversation.deep ? "深度推理" : "快速回答";
  $("#chat-subtitle").textContent = `${channel} · ${conversation.messages.length} 条消息`;
}

function updateYieldBadge(meta) {
  const badge = $("#yield-badge");
  if (!badge) return;
  const yielding = Boolean(meta && (meta.yielding || meta.inspectionRunning));
  badge.hidden = !yielding;
  badge.textContent = meta && meta.yielding ? "巡检优先，回答暂缓" : "巡检进行中";
  badge.title = yielding ? "后台巡检正在使用 AI，你的回复可能需要等一会儿" : "";
}

function updateComposer() {
  const streaming = Boolean(state.streamingId);
  $("#btn-stop").hidden = !streaming;
  $("#btn-send").hidden = streaming;
  updateDeepToggle();
  syncSendButton();
  if (state.streamingId) $("#live-status").textContent = "AI 正在回复";
  else $("#live-status").textContent = "";
  const narrow = window.matchMedia("(max-width: 520px)").matches;
  if (state.conversation?.mode === "ops") {
    $("#input").placeholder = narrow
      ? "询问实时指标…"
      : "询问实时指标…（Enter 换行，Shift+Enter 发送）";
  } else if (state.conversation?.mode === "cs") {
    $("#input").placeholder = narrow
      ? "请描述您的问题…"
      : "请描述您的问题…（Enter 换行，Shift+Enter 发送）";
  } else {
    // 窄屏上完整的键盘提示会换行并撑出滚动条：统一收短成一行
    $("#input").placeholder = narrow
      ? "输入消息…"
      : "输入消息…（Enter 换行，Shift+Enter 发送）";
  }
  autoGrow();
  positionToastStack();
}

/** 深度推理只对 RAG / 自由对话开放；OPS / CS 的通道固定，不显示开关 */
function supportsDeepReasoning(conversation = state.conversation) {
  return Boolean(conversation) && (conversation.mode === "rag" || conversation.mode === "chat");
}

function updateDeepToggle() {
  const button = $("#btn-deep");
  if (!button) return;
  const visible = isChatView() && supportsDeepReasoning();
  button.hidden = !visible;
  if (!visible) return;
  const active = Boolean(state.conversation.deep);
  const disabled = Boolean(state.deepUpdating || state.sending || state.streamingId);
  button.setAttribute("aria-pressed", String(active));
  button.setAttribute("aria-disabled", String(disabled));
  button.setAttribute("aria-label", active ? "当前深度推理，点击切回快速回答" : "当前快速回答，点击开启深度推理");
  button.title = disabled
    ? "发送或生成中暂不能切换，等当前回复完成或先停止"
    : active
      ? "当前是深度推理；点击切回快速回答"
      : "当前是快速回答；点击开启深度推理（更严谨，较慢）";
}

async function toggleDeepReasoning() {
  if (!state.conversation || !supportsDeepReasoning()) return;
  if (state.deepUpdating) return;
  if (state.streamingId || state.sending) {
    feedback("发送或生成中暂不能切换深度推理，等当前回复完成或先停止", "error");
    return;
  }
  const conversationId = state.conversation.id;
  const next = !state.conversation.deep;
  state.deepUpdating = true;
  updateDeepToggle();
  try {
    const fresh = await api.updateConversationDeep(conversationId, next);
    if (state.conversation?.id !== conversationId) return;
    state.conversation = fresh;
    state.lastConversationStamp = stampOf(fresh);
    updateHeader();
    updateDeepToggle();
    // 开启/关闭都应出现在输入框左上方，不能因为“关闭”文案较短就跳回顶部灵动岛。
    toast(next
      ? "深度推理已开启：后续回复更严谨，速度会慢一些"
      : "已切回快速回答：后续回复会更快", { replaceKey: "deep-reasoning" });
    loadConversations();
  } catch (error) {
    handleApiError(error);
  } finally {
    state.deepUpdating = false;
    updateDeepToggle();
  }
}

/** 空输入时发送键保持暗色且不可点；有内容才亮起 */
function syncSendButton() {
  const send = $("#btn-send");
  if (!send) return;
  const hasText = Boolean($("#input")?.value.trim());
  send.disabled = state.sending || !state.conversation || !hasText || Boolean(state.streamingId);
}

function updateTtsButton() {
  const active = settings.ttsEnabled && settings.autoRead;
  const button = $("#btn-tts");
  if (!button) return;
  button.classList.toggle("active", active);
  button.setAttribute("aria-pressed", String(active));
  button.setAttribute("aria-label", active ? "关闭自动朗读" : "开启自动朗读");
  button.title = active ? "自动朗读已开启（点击关闭）" : "自动朗读已关闭（点击开启）";
  setPillStateText(button, active);
}

/** 点击顶栏开关时给一次短暂反馈 */
function flashTopbarPill(button) {
  if (!button || button.hidden) return;
  button.classList.remove("is-flash");
  void button.offsetWidth;
  button.classList.add("is-flash");
  clearTimeout(button._pillFlashTimer);
  button._pillFlashTimer = setTimeout(() => button.classList.remove("is-flash"), 900);
}

let actionIslandTimer = 0;
let actionIslandHideTimer = 0;
let actionIslandAnchor = null;

/** 把动作岛贴到触发按钮下方：左边缘与按钮左边缘对齐，空间不够时自动翻到上方。 */
function positionActionIsland(island, anchor) {
  if (!anchor || !anchor.isConnected) {
    island.classList.remove("is-anchored", "is-above");
    island.style.removeProperty("left");
    island.style.removeProperty("top");
    island.style.removeProperty("--action-island-tail-left");
    actionIslandAnchor = null;
    return;
  }
  const rect = anchor.getBoundingClientRect();
  const viewportWidth = window.visualViewport?.width ?? window.innerWidth;
  const viewportHeight = window.visualViewport?.height ?? window.innerHeight;
  if (rect.bottom < 0 || rect.top > viewportHeight) {
    island.classList.remove("is-anchored", "is-above");
    island.style.removeProperty("left");
    island.style.removeProperty("top");
    island.style.removeProperty("--action-island-tail-left");
    actionIslandAnchor = null;
    return;
  }
  const box = island.getBoundingClientRect();
  const margin = 8;
  const gap = 8;
  island.classList.add("is-anchored");
  let left = Math.min(
    Math.max(margin, rect.left),
    Math.max(margin, viewportWidth - box.width - margin),
  );
  let top = rect.bottom + gap;
  const above = top + box.height > viewportHeight - margin;
  if (above) top = rect.top - box.height - gap;
  top = Math.min(Math.max(margin, top), Math.max(margin, viewportHeight - box.height - margin));
  island.classList.toggle("is-above", above);
  const leftRounded = Math.round(left);
  // 小尖角始终指向按钮中心；左对齐后不能再用固定的右侧偏移。
  const tailMax = Math.max(8, box.width - 18);
  const tailLeft = Math.min(
    tailMax,
    Math.max(8, rect.left + rect.width / 2 - leftRounded - 5),
  );
  island.style.left = `${leftRounded}px`;
  island.style.top = `${Math.round(top)}px`;
  island.style.setProperty("--action-island-tail-left", `${Math.round(tailLeft)}px`);
  actionIslandAnchor = anchor;
}

/** 复制等轻量动作共用一座迷你灵动岛；连续触发只重置同一节点，绝不堆叠 */
function showActionIsland(message, tone = "success", anchor = null) {
  const island = $("#action-island");
  const text = $("#action-island-text");
  if (!island || !text) return;
  text.textContent = message;
  island.classList.toggle("is-error", tone === "error");
  island.classList.remove("is-hiding");
  clearTimeout(actionIslandTimer);
  clearTimeout(actionIslandHideTimer);
  island.hidden = false;
  // 先关动画再量尺寸：入场 scale 会让 getBoundingClientRect 变窄，
  // 若此时算右边缘，动画放大后会比按钮多出几像素。
  island.style.animation = "none";
  positionActionIsland(island, anchor);
  void island.offsetWidth;
  island.style.animation = "";
  actionIslandTimer = setTimeout(hideActionIsland, 1600);
}

function hideActionIsland() {
  const island = $("#action-island");
  if (!island || island.hidden) return;
  clearTimeout(actionIslandTimer);
  actionIslandAnchor = null;
  island.classList.add("is-hiding");
  actionIslandHideTimer = setTimeout(() => {
    island.hidden = true;
    island.classList.remove("is-hiding");
  }, 200);
}

/** 短反馈（≤20 字）统一走迷你灵动岛，连续触发不堆叠；长说明保留 toast 以便读全。 */
function feedback(message, tone = "success") {
  const text = String(message ?? "");
  if (text.length <= 20) showActionIsland(text, tone);
  else toast(text, { replaceKey: `feedback:${tone}:${text}` });
}

function refreshReadButtons(root) {
  const nodes = root ? [root] : $$(".msg[data-id]");
  for (const el of nodes) {
    const button = el.querySelector?.('[data-act="read"]');
    if (!button) continue;
    const speaking = tts.isSpeaking(el.dataset.id);
    button.textContent = speaking ? "停止朗读" : "朗读";
    button.classList.toggle("active", speaking);
  }
}

function autoGrow() {
  const input = $("#input");
  if (!input) return;
  if (!input.value) {
    // 空输入回到 rows=1 的自然高度；不能让长 placeholder 的 scrollHeight 把输入框撑高并露出滚动条
    input.style.height = "";
    return;
  }
  input.style.height = "auto";
  input.style.height = `${Math.min(input.scrollHeight, 168)}px`;
}

// ---------------------------------------------------------------- 滚动

function isNearBottom(limit = 96) {
  const box = $("#messages");
  return box.scrollHeight - box.scrollTop - box.clientHeight < limit;
}

function scrollToBottom(force) {
  const box = $("#messages");
  if (!box) return;
  if (!force && !state.stickToBottom) return;
  // 必须瞬时贴底：流式 snapshot 很密，smooth 会留下一条未完成的滚动动画，
  // 用户这时再拖动就会产生“被往后拽”的对抗感。
  box.scrollTop = box.scrollHeight;
  state.lastScrollTop = box.scrollTop;
  if (force) state.stickToBottom = true;
  updateJumpButton();
}

function updateJumpButton() {
  const button = $("#btn-jump");
  if (!button) return;
  button.hidden = isNearBottom();
}



// ---------------------------------------------------------------- 设置弹层

const MODAL_IDS = {
  // confirm 可以叠在设置弹窗上，必须排在最前：activeModal() 取第一个可见项，Esc/Tab 陷阱才会落在最顶层确认框
  confirm: "#confirm-modal",
  settings: "#settings-modal",
};
let modalReturnFocus = null;
let modalUnderConfirm = null;
let confirmResolver = null;
const knowledgeRebuildState = { running: false, message: "", tone: "" };
const knowledgeDocsState = { loading: false, loaded: false, busy: false, items: [] };

function activeModal() {
  return Object.values(MODAL_IDS).map((id) => $(id)).find((el) => el && !el.hidden) || null;
}

function focusableIn(root) {
  return $$('button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])', root)
    .filter((el) => el.offsetParent !== null);
}

function openModal(name, focusSelector = null) {
  const modal = $(MODAL_IDS[name]);
  if (!modal) return;
  if (name === "confirm") {
    modalUnderConfirm = Object.values(MODAL_IDS)
      .map((id) => $(id))
      .find((el) => el && el !== modal && !el.hidden) || null;
    if (modalUnderConfirm) modalUnderConfirm.inert = true;
  }
  modalReturnFocus = document.activeElement;
  modal.hidden = false;
  requestAnimationFrame(() => {
    const target = (focusSelector && $(focusSelector, modal)) || focusableIn(modal)[0];
    target?.focus();
  });
}

function confirmAction({ title = "确认操作", message = "", okLabel = "确认", danger = true } = {}) {
  $("#confirm-title").textContent = title;
  $("#confirm-message").textContent = message;
  const ok = $("#confirm-ok");
  ok.textContent = okLabel;
  ok.classList.toggle("danger", danger);
  ok.classList.toggle("primary", !danger);
  openModal("confirm");
  return new Promise((resolve) => { confirmResolver = resolve; });
}

function openSettings() {
  syncSettingsForm();
  renderVoiceOptions();
  updateVoiceStatus();
  updateKnowledgeRebuildUi();
  loadKnowledgeDocuments();
  openModal("settings");
  tts.refreshVoices();
}

/** 401 统一落在令牌输入框下方；不再走底部 toast，避免遮挡操作栏 */
function showSettingsAuthError(message) {
  const el = $("#settings-auth-error");
  if (!el) return;
  el.textContent = String(message || "没有访问权限，请填写正确的令牌");
  el.hidden = false;
}

function clearSettingsAuthError() {
  const el = $("#settings-auth-error");
  if (!el) return;
  el.hidden = true;
  el.textContent = "";
}

function saveSettings() {
  readSettingsForm();
  clearSettingsAuthError();
  closeModal("settings");
  updateTtsButton();
  updateHomeStats();
  loadConversations();
  loadAssistantAvatars();
  restartAssetStream();
  feedback("设置已保存");
}

function closeModal(name) {
  const modal = $(MODAL_IDS[name]);
  const wasActive = modal && !modal.hidden;
  if (name === "confirm" && modalUnderConfirm) {
    modalUnderConfirm.inert = false;
    modalUnderConfirm = null;
  }
  if (modal) modal.hidden = true;
  if (name === "confirm" && confirmResolver) {
    const resolve = confirmResolver;
    confirmResolver = null;
    resolve(false);
  }
  if (wasActive && modalReturnFocus?.isConnected) {
    modalReturnFocus.focus();
  }
  modalReturnFocus = null;
}

function setKnowledgeDocStatus(text, tone = "") {
  const status = $("#knowledge-doc-status");
  if (!status) return;
  status.textContent = text || "";
  status.classList.toggle("is-ok", tone === "ok");
  status.classList.toggle("is-error", tone === "error");
}

function knowledgeScopeLabel(scope) {
  return scope === "cs" ? "知识库问答 + 智能客服" : "仅知识库问答";
}

function syncKnowledgeControls() {
  const busy = knowledgeDocsState.busy || knowledgeRebuildState.running;
  const addButton = $("#btn-add-knowledge-doc");
  const fileInput = $("#knowledge-file-input");
  const fileLabel = $(".knowledge-file-btn");
  if (addButton) addButton.disabled = busy;
  if (fileInput) fileInput.disabled = busy;
  if (fileLabel) fileLabel.classList.toggle("is-disabled", busy);
  $$(".knowledge-doc-delete").forEach((button) => { button.disabled = busy; });
}

function renderKnowledgeDocuments() {
  const list = $("#knowledge-doc-list");
  const count = $("#knowledge-doc-count");
  if (!list || !count) return;
  if (knowledgeDocsState.loading) {
    count.textContent = "正在读取…";
    list.innerHTML = `<div class="knowledge-doc-empty">正在读取已添加的资料…</div>`;
    return;
  }
  const items = knowledgeDocsState.items;
  count.textContent = items.length ? `共 ${items.length} 份` : "还没有添加资料";
  if (!items.length) {
    list.innerHTML = `<div class="knowledge-doc-empty">还没有上传自己的资料，目前只使用系统内置的制度与客服文档。</div>`;
    syncKnowledgeControls();
    return;
  }
  list.innerHTML = items.map((doc) => `
    <div class="knowledge-doc-item">
      <div class="knowledge-doc-main">
        <div class="knowledge-doc-title-row">
          <span class="knowledge-doc-name">${escapeHtml(doc.title)}</span>
          <span class="knowledge-doc-badge" data-scope="${escapeHtml(doc.scope)}">${escapeHtml(knowledgeScopeLabel(doc.scope))}</span>
        </div>
        <p class="knowledge-doc-preview">${escapeHtml(doc.preview || "")}</p>
        <span class="knowledge-doc-meta">${Number(doc.charCount) || 0} 字</span>
      </div>
      <button type="button" class="btn small ghost-btn knowledge-doc-delete" data-knowledge-delete="${escapeHtml(doc.id)}">删除</button>
    </div>`).join("");
  syncKnowledgeControls();
}

async function loadKnowledgeDocuments(force = false) {
  if (knowledgeDocsState.loading) return;
  if (knowledgeDocsState.loaded && !force) {
    renderKnowledgeDocuments();
    return;
  }
  knowledgeDocsState.loading = true;
  renderKnowledgeDocuments();
  try {
    const items = await api.listKnowledgeDocuments();
    knowledgeDocsState.items = Array.isArray(items) ? items : [];
    knowledgeDocsState.loaded = true;
  } catch (error) {
    if (error instanceof ApiError && error.code === 401) {
      showSettingsAuthError(error.message);
    }
    knowledgeDocsState.items = [];
    knowledgeDocsState.loaded = false;
    setKnowledgeDocStatus(error?.message || "资料列表读取失败，请稍后重试", "error");
  } finally {
    knowledgeDocsState.loading = false;
    renderKnowledgeDocuments();
  }
}

function reportKnowledgeDocError(error, fallback) {
  let message = error?.message || fallback;
  if (error instanceof ApiError && error.code === 401) {
    showSettingsAuthError(error.message);
    message = "操作失败：访问令牌无效，请先填写正确的令牌。";
  }
  setKnowledgeDocStatus(message, "error");
}

function updateKnowledgeRebuildUi() {
  const button = $("#btn-rebuild-knowledge");
  const status = $("#knowledge-rebuild-status");
  if (!button || !status) return;
  const busy = knowledgeRebuildState.running || knowledgeDocsState.busy;
  button.disabled = busy;
  button.textContent = knowledgeRebuildState.running ? "整理中…" : "更新知识库";
  button.setAttribute("aria-busy", String(knowledgeRebuildState.running));
  status.textContent = knowledgeRebuildState.running
    ? "正在整理知识库，请稍候…"
    : knowledgeRebuildState.message;
  status.classList.toggle("is-ok", knowledgeRebuildState.tone === "ok");
  status.classList.toggle("is-error", knowledgeRebuildState.tone === "error");
  syncKnowledgeControls();
}

async function addKnowledgeTextDocument() {
  if (knowledgeDocsState.busy) return;
  const titleInput = $("#knowledge-doc-title");
  const contentInput = $("#knowledge-doc-content");
  const scopeSelect = $("#knowledge-doc-scope");
  const title = titleInput?.value.trim() || "";
  const content = contentInput?.value.trim() || "";
  if (!title) {
    setKnowledgeDocStatus("请先填写资料标题。", "error");
    titleInput?.focus();
    return;
  }
  if (!content) {
    setKnowledgeDocStatus("请先粘贴资料正文。", "error");
    contentInput?.focus();
    return;
  }

  knowledgeDocsState.busy = true;
  updateKnowledgeRebuildUi();
  setKnowledgeDocStatus("正在保存资料…");
  try {
    await api.createKnowledgeDocument({
      title,
      content,
      scope: scopeSelect?.value || "internal",
    });
    if (titleInput) titleInput.value = "";
    if (contentInput) contentInput.value = "";
    await loadKnowledgeDocuments(true);
    setKnowledgeDocStatus("资料已添加。点击下方“更新知识库”后，问答就会使用这份资料。", "ok");
  } catch (error) {
    reportKnowledgeDocError(error, "保存资料失败，请稍后重试");
  } finally {
    knowledgeDocsState.busy = false;
    updateKnowledgeRebuildUi();
  }
}

async function uploadKnowledgeFile() {
  const input = $("#knowledge-file-input");
  const file = input?.files?.[0];
  if (!file || knowledgeDocsState.busy) return;
  if (file.size > 10 * 1024 * 1024) {
    setKnowledgeDocStatus("单个文件不能超过 10MB。", "error");
    input.value = "";
    return;
  }

  const titleInput = $("#knowledge-doc-title");
  const scopeSelect = $("#knowledge-doc-scope");
  knowledgeDocsState.busy = true;
  updateKnowledgeRebuildUi();
  setKnowledgeDocStatus(`正在读取“${file.name}”…`);
  try {
    const fields = { scope: scopeSelect?.value || "internal" };
    if (titleInput?.value.trim()) fields.title = titleInput.value.trim();
    const created = await api.uploadKnowledgeDocument(file, fields);
    if (titleInput) titleInput.value = "";
    await loadKnowledgeDocuments(true);
    setKnowledgeDocStatus(
      `已添加“${created?.title || file.name}”。点击下方“更新知识库”后问答生效。`,
      "ok",
    );
  } catch (error) {
    reportKnowledgeDocError(error, "文件上传失败，请稍后重试");
  } finally {
    input.value = "";
    knowledgeDocsState.busy = false;
    updateKnowledgeRebuildUi();
  }
}

async function deleteKnowledgeDocument(id) {
  if (knowledgeDocsState.busy) return;
  const doc = knowledgeDocsState.items.find((item) => item.id === id);
  const confirmed = await confirmAction({
    title: "删除资料",
    message: `确定删除「${doc?.title || "这份资料"}」吗？删除后请点击“更新知识库”，问答才不会继续引用这份资料。`,
    okLabel: "确认删除",
    danger: true,
  });
  if (!confirmed) return;

  knowledgeDocsState.busy = true;
  updateKnowledgeRebuildUi();
  setKnowledgeDocStatus("正在删除资料…");
  try {
    await api.deleteKnowledgeDocument(id);
    await loadKnowledgeDocuments(true);
    setKnowledgeDocStatus("资料已删除。点击下方“更新知识库”后生效。", "ok");
  } catch (error) {
    reportKnowledgeDocError(error, "删除资料失败，请稍后重试");
  } finally {
    knowledgeDocsState.busy = false;
    updateKnowledgeRebuildUi();
  }
}

async function rebuildKnowledgeBase() {
  if (knowledgeRebuildState.running || knowledgeDocsState.busy) return;
  const confirmed = await confirmAction({
    title: "更新知识库",
    message: "将重新整理系统内置资料和你上传的资料，并刷新问答用的检索数据。\n\n"
      + "请确认 Ollama（bge-m3）和 Milvus 正在运行；执行期间不要关闭服务，完成后知识库问答会立即使用最新资料。",
    okLabel: "确认更新",
    danger: false,
  });
  if (!confirmed) return;

  knowledgeRebuildState.running = true;
  knowledgeRebuildState.message = "";
  knowledgeRebuildState.tone = "";
  updateKnowledgeRebuildUi();

  try {
    const count = await api.rebuildKnowledge();
    const chunks = Number.isFinite(Number(count)) ? Number(count) : 0;
    knowledgeRebuildState.message = `知识库已更新，共整理出 ${chunks} 个内容片段。`;
    knowledgeRebuildState.tone = "ok";
  } catch (error) {
    let message = error?.message || "更新知识库失败，请稍后重试";
    if (error instanceof ApiError && error.code === 401) {
      showSettingsAuthError(error.message);
      message = "更新知识库失败：访问令牌无效，请先填写正确的令牌。";
    }
    knowledgeRebuildState.message = message;
    knowledgeRebuildState.tone = "error";
  } finally {
    knowledgeRebuildState.running = false;
    updateKnowledgeRebuildUi();
  }
}

// ---------------------------------------------------------------- 侧栏 / 视口

function toggleSidebarFromMenu(keyboard = false) {
  if (document.body.classList.contains("sidebar-open")) {
    closeSidebar();
    return;
  }
  if (isDesktopSidebarViewport()
      && document.body.classList.contains("sidebar-collapsed")) {
    setSidebarCollapsed(false, true, keyboard);
    return;
  }
  openSidebar();
}

function openSidebar() {
  // 桌面端不存在抽屉遮罩：若处于收起态，直接展开侧栏，避免出现“只见遮罩不见侧栏”。
  if (isDesktopSidebarViewport()) {
    setSidebarCollapsed(false, true, true);
    return;
  }
  document.body.classList.remove("sidebar-collapsed");
  document.body.classList.add("sidebar-open");
  $("#scrim").hidden = false;
  syncSidebarButtonState(true);
}

function closeSidebar() {
  document.body.classList.remove("sidebar-open");
  const scrim = $("#scrim");
  if (scrim) scrim.hidden = true;
  syncSidebarButtonState(false);
}

function syncSidebarButtonState(open) {
  const button = $("#btn-menu");
  if (!button) return;
  button.setAttribute("aria-expanded", open ? "true" : "false");
  updateSidebarMenuLabel();
}

/** 视口切换时把侧栏状态归一：桌面只保留折叠/展开，手机只保留抽屉，绝不让遮罩悬空挡住菜单按钮。 */
function syncSidebarForViewport() {
  if (isDesktopSidebarViewport()) {
    closeSidebar();
    document.body.classList.toggle("sidebar-collapsed", readSidebarCollapsedPreference());
  } else {
    document.body.classList.remove("sidebar-collapsed");
    if (!document.body.classList.contains("sidebar-open")) {
      const scrim = $("#scrim");
      if (scrim) scrim.hidden = true;
    }
  }
  syncSidebarButtonState(document.body.classList.contains("sidebar-open"));
}

function setupViewport() {
  const apply = () => {
    const height = window.visualViewport?.height || window.innerHeight;
    document.documentElement.style.setProperty("--app-height", `${height}px`);
  };
  apply();
  window.addEventListener("resize", apply);
  window.addEventListener("resize", updateComposer);
  window.addEventListener("resize", positionToastStack);
  window.visualViewport?.addEventListener("resize", apply);
  window.visualViewport?.addEventListener("resize", positionToastStack);
  window.visualViewport?.addEventListener("scroll", () => {
    apply();
    if (state.stickToBottom) scrollToBottom(false);
  });
  if (window.ResizeObserver) {
    const composer = document.querySelector("#view-chat .composer-main");
    if (composer) new ResizeObserver(positionToastStack).observe(composer);
  }
}

function registerServiceWorker() {
  if (!("serviceWorker" in navigator) || !window.isSecureContext) return;
  // 壳资源已经改为网络优先，页面正常情况下每次加载都是最新版。
  // 这里只处理从旧版缓存优先 SW 升级过来的情况：新 SW 接管后，如果用户还停在空首页，
  // 自动刷新一次拿到新资源；正在对话、输入或弹窗中则不打断，等下次导航自然生效。
  const hadController = Boolean(navigator.serviceWorker.controller);
  let reloading = false;
  const canReloadQuietly = () => !(Boolean(state.conversation)
    || Boolean(activeModal())
    || state.sending
    || Boolean(state.streamingId)
    || Boolean(($("#input")?.value || "").trim()));

  navigator.serviceWorker.addEventListener("controllerchange", () => {
    if (!hadController || reloading || !canReloadQuietly()) return;
    reloading = true;
    location.reload();
  });

  navigator.serviceWorker.register("./sw.js")
    .then((registration) => {
      const checkForUpdate = () => registration.update().catch(() => {});
      checkForUpdate();
      document.addEventListener("visibilitychange", () => {
        if (document.visibilityState === "visible") checkForUpdate();
      });
    })
    .catch(() => { /* 局域网 http 下不可用，不影响主功能 */ });
}

// ---------------------------------------------------------------- 工具

function lastAssistant(messages) {
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i].role === "assistant") return messages[i];
  }
  return null;
}

function assistantName(mode) {
  if (mode === "rag") return "知识库";
  if (mode === "ops") return "运维";
  if (mode === "cs") return "客服";
  return "助手";
}

function modeLabel(mode) {
  return mode === "rag" ? "知识库"
    : mode === "ops" ? "运维"
      : mode === "cs" ? "客服" : "对话";
}

function defaultTitle(mode) {
  return mode === "rag" ? "知识库问答"
    : mode === "ops" ? "运维问答"
      : mode === "cs" ? "智能客服" : "新对话";
}


function nl2br(text) {
  return escapeHtml(text).replaceAll("\n", "<br>");
}


function stampOf(conversation) {
  if (!conversation) return "";
  const last = conversation.messages?.[conversation.messages.length - 1];
  return `${conversation.updatedAt}|${conversation.messages?.length || 0}|${last?.id || ""}|${last?.finish || ""}|${conversation.generating}`;
}

function relativeTime(iso) {
  if (!iso) return "";
  const time = new Date(iso).getTime();
  if (Number.isNaN(time)) return "";
  const diff = Date.now() - time;
  if (diff < 60_000) return "刚刚";
  if (diff < 3_600_000) return `${Math.floor(diff / 60_000)} 分钟前`;
  const date = new Date(time);
  const today = new Date();
  if (date.toDateString() === today.toDateString()) {
    return date.toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit" });
  }
  return date.toLocaleDateString("zh-CN", { month: "2-digit", day: "2-digit" });
}

async function copyText(text, anchor = null) {
  if (!text) return;
  try {
    await navigator.clipboard.writeText(text);
    showActionIsland("已复制", "success", anchor);
  } catch {
    const area = document.createElement("textarea");
    area.value = text;
    area.style.position = "fixed";
    area.style.opacity = "0";
    document.body.append(area);
    area.select();
    try { document.execCommand("copy"); showActionIsland("已复制", "success", anchor); }
    catch { showActionIsland("复制失败，请手动选择文本", "error", anchor); }
    area.remove();
  }
}

function handleApiError(error) {
  if (error instanceof ApiError) {
    // 鉴权失败统一落到设置弹窗内的令牌输入框下方：三个启动请求同时 401 时
    // 只会更新同一处提示，不再叠三条底部 toast；也避免遮挡弹窗底部按钮。
    if (error.code === 401) {
      showSettingsAuthError(error.message);
      if ($("#settings-modal").hidden) openSettings();
      return;
    }
    feedback(error.message, "error");
    return;
  }
  feedback(error?.message || "请求失败", "error");
}

/**
 * 长反馈 toast 不再挂在屏幕右下角：在聊天页贴住输入框左上沿；
 * 弹窗打开时贴住弹窗操作栏上沿，避免压住取消/保存按钮。
 * 输入框高度随多行文本变化时，用 ResizeObserver / resize 同步跟随。
 */
function positionToastStack() {
  const stack = $("#toast-stack");
  if (!stack) return;
  const viewportBottom = window.visualViewport
    ? window.visualViewport.offsetTop + window.visualViewport.height
    : window.innerHeight;
  // 弹窗打开时贴住它的操作栏上沿，而不是压住取消/保存按钮
  const openModal = [...document.querySelectorAll(".modal")].find((modal) => !modal.hidden);
  if (openModal) {
    const panel = openModal.querySelector(".modal-panel");
    const foot = panel?.querySelector(".modal-foot");
    if (panel && foot) {
      const panelRect = panel.getBoundingClientRect();
      const footRect = foot.getBoundingClientRect();
      stack.style.left = `${Math.max(12, Math.round(panelRect.left + 16))}px`;
      stack.style.right = "auto";
      stack.style.bottom = `${Math.max(12, Math.round(viewportBottom - footRect.top + 10))}px`;
      stack.style.maxWidth = `${Math.max(220, Math.min(480, Math.round(panelRect.width - 32)))}px`;
      return;
    }
  }
  const view = $("#view-chat");
  const composer = view && !view.hidden && isChatView()
    ? view.querySelector(".composer-main")
    : null;
  if (!composer) {
    stack.style.removeProperty("left");
    stack.style.removeProperty("right");
    stack.style.removeProperty("bottom");
    stack.style.removeProperty("max-width");
    return;
  }
  const rect = composer.getBoundingClientRect();
  stack.style.left = `${Math.max(12, Math.round(rect.left))}px`;
  stack.style.right = "auto";
  stack.style.bottom = `${Math.max(12, Math.round(viewportBottom - rect.top + 10))}px`;
  stack.style.maxWidth = `${Math.max(220, Math.min(480, Math.round(rect.width)))}px`;
}

const toastTimers = new WeakMap();
const TOAST_MAX_VISIBLE = 3;

function scheduleToastDismiss(el, delay) {
  const previous = toastTimers.get(el);
  if (previous) clearTimeout(previous);
  const timer = window.setTimeout(() => {
    toastTimers.delete(el);
    el.remove();
  }, delay);
  toastTimers.set(el, timer);
}

function toast(message, options = {}) {
  const stack = $("#toast-stack");
  if (!stack) return;
  const key = options.replaceKey ? String(options.replaceKey) : "";
  // 同一条状态通道只保留一个节点：连续开关只更新文字并重置计时，
  // 不新增气泡，也不会把输入框上方的空间越堆越高。
  const existing = key
    ? [...stack.querySelectorAll(".toast")].find((node) => node.dataset.toastKey === key)
    : null;
  if (existing) {
    const text = existing.querySelector("span");
    if (text) text.textContent = String(message ?? "");
    existing.classList.remove("toast-refreshing");
    void existing.offsetWidth; // 重置 CSS 动画，让新状态有一次轻微反馈
    existing.classList.add("toast-refreshing");
    scheduleToastDismiss(existing, options.actionLabel ? 8000 : 3600);
    positionToastStack();
    return;
  }

  while (stack.querySelectorAll(".toast").length >= TOAST_MAX_VISIBLE) {
    const oldest = stack.firstElementChild;
    if (!oldest) break;
    const timer = toastTimers.get(oldest);
    if (timer) clearTimeout(timer);
    toastTimers.delete(oldest);
    oldest.remove();
  }

  const el = document.createElement("div");
  el.className = "toast";
  if (key) el.dataset.toastKey = key;
  const text = document.createElement("span");
  text.textContent = String(message ?? "");
  el.append(text);
  if (options.actionLabel) {
    const action = document.createElement("button");
    action.type = "button";
    action.className = "toast-action";
    action.textContent = options.actionLabel;
    action.addEventListener("click", () => {
      const timer = toastTimers.get(el);
      if (timer) clearTimeout(timer);
      toastTimers.delete(el);
      el.remove();
      options.onAction?.();
    });
    el.append(action);
  }
  positionToastStack();
  stack.append(el);
  scheduleToastDismiss(el, options.actionLabel ? 8000 : 3600);
  el.addEventListener("click", (event) => {
    if (event.target.closest(".toast-action")) return;
    const timer = toastTimers.get(el);
    if (timer) clearTimeout(timer);
    toastTimers.delete(el);
    el.remove();
  });
}
