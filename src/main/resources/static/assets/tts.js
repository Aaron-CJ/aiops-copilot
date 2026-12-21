/* AIOps Copilot — 本地语音朗读适配器（零依赖，不联网）
 *
 * 路线：只使用 Web Speech API 中确认为设备本地的音色（localService === true），
 * 不部署任何模型、不发起任何网络请求；Edge "Online (Natural)" 等云端音色一律排除。
 * 拿不到本地音色的设备默认不朗读，仅允许用户显式开启"系统默认引擎"兜底。
 *
 * 分层：
 *   纯函数（Node 可直接单测）：toSpokenLines / splitSentences / createSentenceFeed / prosodyFor
 *   适配器：createLocalSpeechTts(deps) → speak / begin / feed / flush / stop / unlock / refreshVoices
 */

/* ================= 文本 → 可朗读内容 ================= */

/** 单块最大字数：iOS 约 15 秒会静默截断，中文语速约 4~5 字/秒，50 字留足余量 */
export const MAX_CHUNK_CHARS = 50;

const TERMINATORS = "。！？!?；;…\n";
const SENTENCE_END = "。！？!?；;…";
const CLOSERS = "”’」』）)\"'";

/** 从 from 起找下一个句末位置（换行也算）；ASCII 句点仅在后面是空白/引号/结尾时才算句末，避开 3.14、a.com */
function findTerminator(text, from) {
  for (let i = from; i < text.length; i++) {
    const ch = text[i];
    if (TERMINATORS.includes(ch)) return i;
    if (ch === ".") {
      const next = text[i + 1];
      if (next === undefined || /[\s"')\]]/.test(next)) return i;
    }
  }
  return -1;
}

/** 句末向后吸收紧随的闭合引号/括号与连续句末符号，让 “你好！” 成为一个整体 */
function extendEnd(text, end) {
  let i = end + 1;
  while (i < text.length && (CLOSERS.includes(text[i]) || SENTENCE_END.includes(text[i]))) i++;
  return i;
}

function countChar(s, ch) {
  let n = 0;
  for (const c of s) if (c === ch) n++;
  return n;
}

/** 切片里的强调/动作标记（*）与行内代码（`）必须成对，否则说明切在了标记中间 */
function isBalanced(s) {
  return countChar(s, "*") % 2 === 0 && countChar(s, "`") % 2 === 0;
}

function cleanLine(line) {
  let s = line;
  if (/^[ \t]*来源[:：]/.test(s)) return "";                      // RAG 引用行不朗读
  if (/^[ \t]*(-{3,}|\*{3,}|_{3,})[ \t]*$/.test(s)) return "";   // 水平线
  if (/^[ \t]*\|?[ \t]*:?-{3,}[-\s|:]*$/.test(s)) return "";     // 表格分隔行
  s = s.replace(/~~([^~]+)~~/g, "");
  s = s.replace(/[`~]{2,}([^`~]+)[`~]{2,}/g, "$1").replace(/`([^`]+)`/g, "$1");
  s = s.replace(/\*\*([^*]+)\*\*/g, "$1").replace(/\*([^*\n]+)\*/g, "$1");
  s = s.replace(/!\[[^\]]*\]\([^)]*\)/g, "").replace(/\[([^\]]+)\]\([^)]*\)/g, "$1");
  s = s.replace(/^[ \t]{0,3}#{1,6}[ \t]+/, "").replace(/^[ \t]{0,3}>[ \t]?/, "");
  s = s.replace(/^[ \t]*[-*+][ \t]+\[[ xX]\][ \t]+/, "");
  s = s.replace(/^[ \t]*[-*+][ \t]+/, "").replace(/^[ \t]*\d+[.、)][ \t]+/, "");
  s = s.replace(/^[ \t]*\|/, "").replace(/\|[ \t]*$/, "").replace(/[ \t]*\|[ \t]*/g, "，");
  s = s.replace(/[\p{Extended_Pictographic}\u{FE0F}\u{200D}]/gu, "");
  s = s.replace(/\s+/g, " ").trim();
  s = s.replace(/([，、；：])\1+/g, "$1").replace(/([。！？!?…])[，、；：]+/g, "$1"); // 动作移除后留下的重复停顿
  if (!/[\p{L}\p{N}]/u.test(s)) return "";                           // 只剩标点（如流式切出的孤立闭引号）不读
  return s;
}

/**
 * Markdown 文本 → 可朗读的行（纯函数）。
 * 去掉代码块、来源引用行和各类标记，只保留要读出来的文字。
 */
export function toSpokenLines(src) {
  const text = String(src ?? "");
  return text
    .replace(/```[\s\S]*?(?:```|$)/g, "\n")                     // 代码围栏整段跳过（含未闭合的尾部）
    .replace(/<br\s*\/?>|<\/p>|<p[^>]*>/gi, "\n")
    .split("\n")
    .map((line) => cleanLine(line))
    .filter(Boolean);
}

/**
 * 一行文字 → 若干朗读块：按句切分，超长句优先在语气停顿处切开、找不到再硬切；
 * 相邻短句合并到 maxChars 以内，避免“嗯。”“好的。”这类碎句让引擎反复启停。
 */
export function splitSentences(line, maxChars = MAX_CHUNK_CHARS) {
  const text = String(line ?? "").replace(/\s+/g, " ").trim();
  const pieces = [];
  let start = 0;
  while (start < text.length) {
    const t = findTerminator(text, start);
    const end = t < 0 ? text.length : extendEnd(text, t);
    let rest = text.slice(start, end).trim();
    while (rest.length > maxChars) {
      let cut = -1;
      for (const sep of ["，", ",", "、", "：", ":", "；", ";", " ", "—"]) {
        const i = rest.lastIndexOf(sep, maxChars);
        if (i > cut) cut = i;
      }
      if (cut < Math.min(10, maxChars >> 1)) cut = maxChars - 1;
      pieces.push(rest.slice(0, cut + 1).trim());
      rest = rest.slice(cut + 1).trim();
    }
    if (rest) pieces.push(rest);
    start = end;
  }
  const out = [];
  for (const p of pieces) {
    const last = out[out.length - 1];
    if (last !== undefined && last.length + p.length <= maxChars) out[out.length - 1] = last + p;
    else out.push(p);
  }
  return out.filter(Boolean);
}

/**
 * 流式句扫描器：把不断增长的回答文本切成"已完整、可安全朗读"的原始片段。
 * 只在句末切，且切片里的 * 与 ` 必须成对（不切断强调/代码）；代码围栏整段跳过。
 * final = true 时把残余也吐出（流结束时调用）。
 */
export function createSentenceFeed() {
  let consumed = 0;
  let fenceOpen = false;

  function scan(text, final = false) {
    const out = [];
    const push = (raw) => {
      const s = raw.replace(/\s+$/, "");
      if (s) out.push(s);
    };
    for (;;) {
      while (consumed < text.length && /\s/.test(text[consumed])) consumed++;
      if (consumed >= text.length) break;
      const rest = text.slice(consumed);
      if (fenceOpen || rest.startsWith("```")) {
        if (!fenceOpen) {
          fenceOpen = true;
          consumed += 3;
          continue;
        }
        const close = rest.indexOf("```");
        if (close < 0) {
          if (!final) break;
          consumed = text.length;
          fenceOpen = false;
          break;
        }
        const nl = text.indexOf("\n", consumed + close + 3);
        consumed = nl < 0 ? text.length : nl + 1;
        fenceOpen = false;
        continue;
      }
      const t = findTerminator(text, consumed);
      if (t < 0) {
        if (!final) break;
        push(text.slice(consumed));
        consumed = text.length;
        break;
      }
      let end = extendEnd(text, t);
      let slice = text.slice(consumed, end);
      while (!isBalanced(slice)) {
        const t2 = findTerminator(text, end);
        if (t2 < 0) break;
        end = extendEnd(text, t2);
        slice = text.slice(consumed, end);
      }
      if (!isBalanced(slice)) {
        if (!final) break;                       // 标记跨句未闭合：等后续内容
        push(text.slice(consumed));
        consumed = text.length;
        break;
      }
      push(slice);
      consumed = end;
    }
    return out;
  }

  return { scan, get consumed() { return consumed; } };
}

/**
 * 标点驱动的轻量语调：接口只有语速/音调两个旋钮，用标点做小幅起伏。
 * 感叹句略快略高，问句尾音略高，省略号放慢放低；prosody 关闭时原样返回用户设置。
 */
export function prosodyFor(text, settings = {}) {
  const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
  const base = {
    rate: clamp(Number(settings.rate) || 1, 0.5, 2),
    pitch: clamp(Number(settings.pitch) || 1, 0.5, 1.5),
  };
  if (settings.prosody === false) return base;
  const t = String(text ?? "").replace(/[”’」』）)"' ]+$/, "");
  let rate = 1;
  let pitch = 1;
  if (/[！!]$/.test(t)) { rate = 1.05; pitch = 1.06; }
  else if (/[？?]$/.test(t)) { pitch = 1.04; }
  else if (/(…|\.{3,}|—)$/.test(t)) { rate = 0.9; pitch = 0.97; }
  return { rate: clamp(base.rate * rate, 0.5, 2), pitch: clamp(base.pitch * pitch, 0.5, 1.5) };
}

/* ================= 适配器 ================= */

function voiceRank(v) {
  const lang = String(v.lang || "").toLowerCase();
  if (/^(zh|cmn)([-_](cn|hans))*$/.test(lang)) return 0;   // zh / zh-CN / zh_Hans / cmn-Hans-CN
  if (/^(zh|cmn)/.test(lang)) return 1;
  return 2;
}

function voiceOrder(a, b) {
  return voiceRank(a) - voiceRank(b) || String(a.name).localeCompare(String(b.name), "zh");
}

/**
 * 创建本地朗读适配器。deps 全部可注入（synth / Utterance 可换成假对象做单测）：
 *   getSettings()     → { ttsEnabled, voiceURI, rate, pitch, prosody, engineFallback }
 *   onStateChange(s)  → { speakingId, busy }，用于刷新按钮状态
 *   onUnavailable(r)  → unsupported | muted | noLocalVoice | engineError | stalled
 *   onVoicesChange()  → 本地音色列表变化
 */
export function createLocalSpeechTts(deps = {}) {
  const w = typeof window !== "undefined" ? window : undefined;
  const synth = deps.synth ?? (w && w.speechSynthesis);
  const Utterance = deps.Utterance ?? (w && w.SpeechSynthesisUtterance);
  const getSettings = deps.getSettings ?? (() => ({}));
  const onStateChange = deps.onStateChange ?? (() => {});
  const onUnavailable = deps.onUnavailable ?? (() => {});
  const onVoicesChange = deps.onVoicesChange ?? (() => {});
  const supported = Boolean(synth && Utterance);
  const maxChars = deps.maxChars ?? MAX_CHUNK_CHARS;
  const resumeDelay = deps.resumeDelay ?? 120;        // cancel 后稍等再 speak（iOS 立刻 speak 会被丢弃）
  const watchdogMin = deps.watchdogMin ?? 8000;       // 引擎无响应兜底：按字数估算，最短 watchdogMin
  const watchdogBase = deps.watchdogBase ?? 4000;
  const watchdogPerChar = deps.watchdogPerChar ?? 400;

  let allVoices = [];
  let localVoices = [];
  let gen = 0;                 // 代际号：每次中止 +1，让在途的 onend/onerror/定时器全部失效
  let current = null;          // 正在朗读的 { text, utterance }
  let queue = [];
  let speakingId = null;
  let feeds = new Map();       // 流式朗读中尚未结束的消息 id → 句扫描器
  let watchdog = null;
  let pumpTimer = null;
  let cancelAt = 0;
  let stalls = 0;
  let unlocked = false;

  function refreshVoices() {
    if (!supported) return;
    allVoices = synth.getVoices() || [];
    localVoices = allVoices.filter((v) => v.localService === true).sort(voiceOrder);
    onVoicesChange(localVoices.slice(), allVoices.length);
  }

  if (supported) {
    if (typeof synth.addEventListener === "function") synth.addEventListener("voiceschanged", refreshVoices);
    else synth.onvoiceschanged = refreshVoices;
    // 部分浏览器（Chrome/Edge）的 voiceschanged 不保证触发，初始 getVoices 也可能为空：
    // 创建时主动取一次，首次进入设置页时音色列表不是空的。
    refreshVoices();
  }

  function emit() {
    onStateChange({ speakingId, busy: Boolean(current) || queue.length > 0 });
  }

  function clearTimers() {
    clearTimeout(watchdog);
    watchdog = null;
    clearTimeout(pumpTimer);
    pumpTimer = null;
  }

  /** 中止一切：在途 utterance、队列、流式扫描器与定时器；空闲时不对引擎调 cancel */
  function halt() {
    const idle = speakingId === null && !current && !queue.length && feeds.size === 0;
    gen++;
    clearTimers();
    current = null;
    queue = [];
    feeds.clear();
    stalls = 0;
    if (supported && !idle) {
      try { synth.cancel(); } catch {}
      cancelAt = Date.now();
    }
  }

  function finish() {
    speakingId = null;
    feeds.clear();
    emit();
  }

  /** 用户选的音色若仍是本地音色则用它；否则回落到首选中文音色；
   *  一个本地音色都没有时看 engineFallback */
  function resolveVoice() {
    const s = getSettings();
    // 用户在设置里显式选的本地音色优先
    const picked = s.voiceURI && localVoices.find((v) => v.voiceURI === s.voiceURI);
    if (picked) return { voice: picked };
    const fallback = localVoices.find((v) => voiceRank(v) === 0) || localVoices[0];
    if (fallback) return { voice: fallback };
    if (s.engineFallback) return { voice: null, engineDefault: true };
    return null;
  }

  function enqueue(src) {
    for (const line of toSpokenLines(src)) queue.push(...splitSentences(line, maxChars));
  }

  function schedulePump(delay) {
    const wait = Math.max(delay, cancelAt + resumeDelay - Date.now());
    clearTimeout(pumpTimer);
    pumpTimer = setTimeout(pump, wait);
  }

  function pump() {
    pumpTimer = null;
    if (!supported || current) return;
    if (!queue.length) {
      if (speakingId !== null && !feeds.has(speakingId)) finish();
      return;
    }
    const target = resolveVoice();
    if (!target) {
      halt();
      speakingId = null;
      emit();
      onUnavailable("noLocalVoice");
      return;
    }
    const text = queue.shift();
    const u = new Utterance(text);
    if (target.voice) { u.voice = target.voice; u.lang = target.voice.lang; }
    else u.lang = "zh-CN";
    const p = prosodyFor(text, getSettings());
    u.rate = p.rate;
    u.pitch = p.pitch;
    const myGen = gen;
    const done = (advance) => {
      if (myGen !== gen || !current) return false;
      current = null;
      clearTimeout(watchdog);
      watchdog = null;
      if (advance) schedulePump(0);
      else finish();
      return true;
    };
    u.onend = () => { stalls = 0; done(true); };
    u.onerror = (e) => {
      const err = e && e.error;
      if (err === "interrupted" || err === "canceled") return;   // 我们自己 cancel 的
      if (done(false)) onUnavailable("engineError");
    };
    current = { text, utterance: u };
    emit();
    watchdog = setTimeout(() => {
      if (myGen !== gen || !current) return;
      try { synth.cancel(); } catch {}
      cancelAt = Date.now();
      current = null;
      if (++stalls >= 2) {              // 连续两块都没反应：引擎已死，别让用户干等
        halt();
        speakingId = null;
        emit();
        onUnavailable("stalled");
        return;
      }
      schedulePump(resumeDelay);
    }, Math.max(watchdogMin, Math.round((text.length * watchdogPerChar) / Math.max(0.5, p.rate)) + watchdogBase));
    synth.speak(u);
  }

  /** 整段文本一次朗读（手动点"朗读"） */
  function speak(src, id, options = {}) {
    if (!supported) { onUnavailable("unsupported"); return false; }
    if (options.ignoreMute !== true && getSettings().ttsEnabled === false) { onUnavailable("muted"); return false; }
    halt();
    speakingId = id ?? null;
    enqueue(src);
    emit();
    schedulePump(resumeDelay);
    return true;
  }

  /** 流式朗读：先为消息占位，之后句子到达时 feed，流结束时 flush */
  function begin(id) {
    if (!supported) return false;
    halt();
    speakingId = id;
    feeds.set(id, createSentenceFeed());
    emit();
    return true;
  }

  function feed(text, id) {
    if (speakingId !== id) return;
    const f = feeds.get(id);
    if (!f) return;
    for (const raw of f.scan(text, false)) enqueue(raw);
    if (!current && queue.length) schedulePump(0);
  }

  function flush(text, id) {
    if (speakingId !== id) return;
    const f = feeds.get(id);
    if (!f) return;
    for (const raw of f.scan(text, true)) enqueue(raw);
    feeds.delete(id);
    schedulePump(0);
  }

  function stop() {
    if (!supported || (speakingId === null && !current && !queue.length)) return;
    halt();
    speakingId = null;
    emit();
  }

  /** iOS 要求首次 speak 落在用户手势内，之后才能异步朗读：用手势内的空 utterance 完成激活 */
  function unlock() {
    if (!supported || unlocked) return;
    unlocked = true;
    try {
      // 手势内调用 getVoices 既触发 Chromium 异步加载音色，也顺便刷新列表；
      // 只调用不消费返回值（原实现）等于白触发一次，列表仍可能是空。
      refreshVoices();
      if (synth.paused) synth.resume();
      if (!current) synth.speak(new Utterance(""));
    } catch {}
  }

  return {
    supported,
    speak,
    begin,
    feed,
    flush,
    stop,
    unlock,
    refreshVoices,
    isSpeaking: (id) => (id === undefined ? speakingId !== null : speakingId === id),
    get speakingId() { return speakingId; },
    localVoices: () => localVoices.slice(),
  };
}
