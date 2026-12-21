// 前端本地朗读适配器（assets/tts.js）的纯函数与队列逻辑单测，零依赖：
//   node --test src/test/frontend/tts.test.mjs
// 需要用 Node >= 22（默认自动识别 ES 模块）；Node 20.10~21 需加 --experimental-detect-module，
// 否则 .js 会被当成 CommonJS，import 直接报 "Named export not found"。
// Gradle 不扫描本目录（test sourceSet 只认 src/test/java）；前端测试由 CI 的 Node 步骤单独执行。
import { test } from "node:test";
import assert from "node:assert/strict";
import {
  MAX_CHUNK_CHARS,
  toSpokenLines,
  splitSentences,
  createSentenceFeed,
  prosodyFor,
  createLocalSpeechTts,
} from "../../main/resources/static/assets/tts.js";

/* ================= 文本清洗 ================= */

test("toSpokenLines：去掉 Markdown 标记、代码块、表格与来源行，只留要读的文字", () => {
  const src = [
    "## 差旅标准",
    "- 住宿 **每晚 800 元**，`超标` 部分自理，详见[规定](https://example.com/a)。",
    "1. 第一条",
    "> 引用内容",
    "| 项目 | 标准 |",
    "|---|---|",
    "| 住宿 | 800 |",
    "---",
    "**注意**：周末除外 🎉",
    "",
    "来源：CloudWeaver 内部行政规定",
  ].join("\n");
  assert.deepEqual(toSpokenLines(src), [
    "差旅标准",
    "住宿 每晚 800 元，超标 部分自理，详见规定。",
    "第一条",
    "引用内容",
    "项目，标准",
    "住宿，800",
    "注意：周末除外",
  ]);
});

test("toSpokenLines：代码围栏整段跳过，流式截断留下的未闭合围栏也跳过", () => {
  assert.deepEqual(toSpokenLines("步骤：\n```bash\nnpm install\n```\n然后执行。"), ["步骤：", "然后执行。"]);
  assert.deepEqual(toSpokenLines("先做这个。\n```\nnpm install"), ["先做这个。"]);
});

test("toSpokenLines：斜体与括号是正文，照常朗读", () => {
  assert.deepEqual(toSpokenLines("*注意*：这里的（以下简称“公司”）指代甲方。"),
    ["注意：这里的（以下简称“公司”）指代甲方。"]);
});

test("toSpokenLines：加粗是强调照常朗读", () => {
  assert.deepEqual(toSpokenLines("**记住**，门在左边。"), ["记住，门在左边。"]);
});

test("toSpokenLines：只剩标点的片段不读（流式可能切出孤立的闭引号）", () => {
  assert.deepEqual(toSpokenLines("”"), []);
  assert.deepEqual(toSpokenLines("“你好！”"), ["“你好！”"]);
});

/* ================= 分句 ================= */

test("splitSentences：相邻短句合并，避免碎句让引擎反复启停", () => {
  assert.deepEqual(splitSentences("“嗯。”“好的。”“走吧。”"), ["“嗯。”“好的。”“走吧。”"]);
});

test("splitSentences：超长句在停顿处切开，每块不超过上限", () => {
  const withCommas = "一二三四，".repeat(12) + "尾。";
  const chunks = splitSentences(withCommas);
  assert.deepEqual(chunks.map((c) => c.length), [50, 12]);
  assert.ok(chunks.every((c) => c.length <= MAX_CHUNK_CHARS));
});

test("splitSentences：没有任何标点的超长句硬切，不丢字", () => {
  const chunks = splitSentences("字".repeat(120));
  assert.deepEqual(chunks.map((c) => c.length), [50, 50, 20]);
  assert.equal(chunks.join(""), "字".repeat(120));
});

/* ================= 流式句扫描 ================= */

test("createSentenceFeed：句子一完整就吐出，残余等 flush", () => {
  const f = createSentenceFeed();
  assert.deepEqual(f.scan("你好。"), ["你好。"]);
  assert.deepEqual(f.scan("你好。今天"), []);
  assert.deepEqual(f.scan("你好。今天天气很好！"), ["今天天气很好！"]);
  assert.deepEqual(f.scan("你好。今天天气很好！对吧"), []);
  assert.deepEqual(f.scan("你好。今天天气很好！对吧", true), ["对吧"]);
});

test("createSentenceFeed：强调标记跨句时等到闭合再吐，不切在标记中间", () => {
  const f = createSentenceFeed();
  assert.deepEqual(f.scan("*她笑着说。"), []);
  const slices = f.scan("*她笑着说。*“你好。”");
  assert.deepEqual(slices, ["*她笑着说。*“你好。”"]);
  assert.deepEqual(toSpokenLines(slices[0]), ["她笑着说。“你好。”"]);
});

test("createSentenceFeed：代码围栏整段跳过", () => {
  const f = createSentenceFeed();
  assert.deepEqual(f.scan("示例：\n```js\nconsole.log(1)\n"), ["示例："]);
  assert.deepEqual(f.scan("示例：\n```js\nconsole.log(1)\n```\n完毕。"), ["完毕。"]);
});

/* ================= 语调 ================= */

test("prosodyFor：感叹略快略高、问句尾音略高、省略号放慢放低", () => {
  assert.deepEqual(prosodyFor("出发！", {}), { rate: 1.05, pitch: 1.06 });
  assert.deepEqual(prosodyFor("是吗？"), { rate: 1, pitch: 1.04 });
  assert.deepEqual(prosodyFor("也许吧……"), { rate: 0.9, pitch: 0.97 });
  assert.deepEqual(prosodyFor("好的。"), { rate: 1, pitch: 1 });
  assert.deepEqual(prosodyFor("“你好！”"), { rate: 1.05, pitch: 1.06 });
});

test("prosodyFor：关闭语气变化时原样返回用户设置，并夹在合法范围内", () => {
  assert.deepEqual(prosodyFor("出发！", { prosody: false, rate: 1.2 }), { rate: 1.2, pitch: 1 });
  assert.equal(prosodyFor("出发！", { pitch: 1.5 }).pitch, 1.5);
});

/* ================= 适配器（假 speechSynthesis） ================= */

const VOICES = [
  { name: "Microsoft Xiaoxiao Online (Natural)", lang: "zh-CN", voiceURI: "XiaoxiaoOnline", localService: false },
  { name: "Google 普通话（中国大陆）", lang: "zh-CN", voiceURI: "Google", localService: false },
  { name: "Microsoft Yaoyao", lang: "zh-CN", voiceURI: "Yaoyao", localService: true },
  { name: "Microsoft Huihui", lang: "zh-CN", voiceURI: "Huihui", localService: true },
  { name: "Microsoft Zira", lang: "en-US", voiceURI: "Zira", localService: true },
];

class FakeUtterance {
  constructor(text) { this.text = text; }
}

function fakeSynth(voices = VOICES) {
  return {
    spoken: [],
    cancelled: 0,
    getVoicesCalls: 0,
    listeners: {},
    getVoices() {
      this.getVoicesCalls++;
      return voices;
    },
    addEventListener(type, fn) { this.listeners[type] = fn; },
    speak(u) { this.spoken.push(u); },
    cancel() {
      this.cancelled++;
      const u = this.spoken[this.spoken.length - 1];
      if (u && u.onerror) u.onerror({ error: "interrupted" });
    },
    end() {
      const u = this.spoken[this.spoken.length - 1];
      if (u && u.onend) u.onend();
    },
  };
}

function setup(options = {}) {
  const synth = fakeSynth(options.voices);
  const settings = { ttsEnabled: true, voiceURI: "", rate: 1, pitch: 1, prosody: true, engineFallback: false, ...options.settings };
  const events = { states: [], unavailable: [], voiceChanges: 0 };
  const tts = createLocalSpeechTts({
    synth,
    Utterance: FakeUtterance,
    getSettings: () => settings,
    onStateChange: (s) => events.states.push(s),
    onUnavailable: (r) => events.unavailable.push(r),
    onVoicesChange: () => events.voiceChanges++,
    resumeDelay: 0,
    maxChars: options.maxChars ?? 4,
    watchdogMin: options.watchdogMin ?? 1000,
    watchdogBase: 0,
    watchdogPerChar: 0,
  });
  // 创建时适配器会主动调用一次 getVoices（不依赖 voiceschanged），这里不再重复 refresh
  return { tts, synth, settings, events };
}

const tick = (ms = 5) => new Promise((resolve) => setTimeout(resolve, ms));

test("适配器：创建与 unlock 都主动拉取音色，不依赖 voiceschanged", () => {
  const { tts, synth, events } = setup();
  assert.equal(events.voiceChanges, 1, "创建时必须主动 getVoices 一次");
  tts.unlock();
  assert.equal(events.voiceChanges, 2, "iOS 手势解锁时也必须刷新一次音色");
  assert.equal(synth.getVoicesCalls, 2);
});

test("适配器：只列本地音色，zh-CN 优先，云端音色一律排除", () => {
  const { tts, events } = setup();
  assert.deepEqual(tts.localVoices().map((v) => v.voiceURI), ["Huihui", "Yaoyao", "Zira"]);
  assert.equal(events.voiceChanges, 1);
});

test("适配器：默认选 zh-CN 本地音色，思考段等用户设置回落", async () => {
  const { tts, synth, settings } = setup();
  tts.speak("你好。", "m1");
  await tick();
  assert.equal(synth.spoken.length, 1);
  assert.equal(synth.spoken[0].voice.voiceURI, "Huihui");
  assert.equal(synth.spoken[0].lang, "zh-CN");

  settings.voiceURI = "XiaoxiaoOnline"; // 旧设置里存的是云端音色：必须回落到本地
  tts.speak("再见。", "m2");
  await tick();
  assert.equal(synth.spoken[1].voice.voiceURI, "Huihui");
});

test("适配器：设备没有本地音色时不朗读，并给出 noLocalVoice 提示", async () => {
  const cloudOnly = VOICES.filter((v) => !v.localService);
  const { tts, synth, events } = setup({ voices: cloudOnly });
  assert.equal(tts.speak("你好。", "m1"), true);
  await tick();
  assert.equal(synth.spoken.length, 0);
  assert.equal(tts.speakingId, null);
  assert.deepEqual(events.unavailable, ["noLocalVoice"]);
});

test("适配器：用户显式开启 engineFallback 后才用系统默认引擎", async () => {
  const cloudOnly = VOICES.filter((v) => !v.localService);
  const { tts, synth, settings } = setup({ voices: cloudOnly, settings: { engineFallback: true } });
  tts.speak("你好。", "m1");
  await tick();
  assert.equal(synth.spoken.length, 1);
  assert.equal(synth.spoken[0].voice, undefined);
  assert.equal(synth.spoken[0].lang, "zh-CN");
  assert.ok(settings.engineFallback);
});

test("适配器：逐块排队朗读，读完后清空朗读状态", async () => {
  const { tts, synth, events } = setup();
  tts.speak("第一句。第二句。第三句。", "m1");
  await tick();
  assert.deepEqual(synth.spoken.map((u) => u.text), ["第一句。"]);
  assert.equal(tts.isSpeaking("m1"), true);
  synth.end();
  await tick();
  synth.end();
  await tick();
  assert.deepEqual(synth.spoken.map((u) => u.text), ["第一句。", "第二句。", "第三句。"]);
  synth.end();
  await tick();
  assert.equal(tts.speakingId, null);
  assert.equal(events.states.at(-1).speakingId, null);
});

test("适配器：stop 立即中止，迟到的 onend 不会继续读下一块", async () => {
  const { tts, synth } = setup();
  tts.speak("第一句。第二句。", "m1");
  await tick();
  tts.stop();
  synth.end(); // 引擎迟到的回调
  await tick();
  assert.deepEqual(synth.spoken.map((u) => u.text), ["第一句。"]);
  assert.equal(tts.speakingId, null);
});

test("适配器：朗读静音时不发声", async () => {
  const { tts, synth, events } = setup({ settings: { ttsEnabled: false } });
  assert.equal(tts.speak("你好。", "m1"), false);
  await tick();
  assert.equal(synth.spoken.length, 0);
  assert.deepEqual(events.unavailable, ["muted"]);
});

test("适配器：流式朗读——feed 逐句入队，flush 读掉残余", async () => {
  const { tts, synth } = setup({ maxChars: 50 });
  assert.equal(tts.begin("m1"), true);
  tts.feed("你好。今天", "m1");                 // 只有“你好。”完整：立刻开读
  await tick();
  assert.deepEqual(synth.spoken.map((u) => u.text), ["你好。"]);
  tts.feed("你好。今天天气很好！", "m1");        // 第二句完整：排队等第一句读完
  await tick();
  assert.deepEqual(synth.spoken.map((u) => u.text), ["你好。"]);
  synth.end();
  await tick();
  assert.deepEqual(synth.spoken.map((u) => u.text), ["你好。", "今天天气很好！"]);
  tts.flush("你好。今天天气很好！对吧", "m1");   // 残余“对吧”没有句末标点，flush 时补读
  await tick();
  assert.deepEqual(synth.spoken.map((u) => u.text), ["你好。", "今天天气很好！"]);
  synth.end();
  await tick();
  assert.deepEqual(synth.spoken.map((u) => u.text), ["你好。", "今天天气很好！", "对吧"]);
  synth.end();
  await tick();
  assert.equal(tts.speakingId, null);
});

test("适配器：流式朗读中途 stop 后，后续 feed 不再入队", async () => {
  const { tts, synth } = setup({ maxChars: 50 });
  tts.begin("m1");
  tts.feed("你好。", "m1");
  await tick();
  tts.stop();
  tts.feed("你好。还有一句。", "m1");
  tts.flush("你好。还有一句。", "m1");
  await tick();
  assert.deepEqual(synth.spoken.map((u) => u.text), ["你好。"]);
});

test("适配器：流式阶段发现没有本地音色，只提示一次并结束", async () => {
  const cloudOnly = VOICES.filter((v) => !v.localService);
  const { tts, synth, events } = setup({ voices: cloudOnly });
  tts.begin("m1");
  tts.feed("你好。", "m1");
  tts.feed("你好。再见。", "m1");
  await tick();
  assert.equal(synth.spoken.length, 0);
  assert.deepEqual(events.unavailable, ["noLocalVoice"]);
  assert.equal(tts.speakingId, null);
});

test("适配器：引擎无响应时看门狗跳过当前块，连续两次判定引擎卡死", async () => {
  const { tts, synth, events } = setup({ watchdogMin: 15 });
  tts.speak("一。二。三。四。", "m1");
  // 两块都没等到 onend：第二块超时后停止并提示 stalled
  // 15ms 看门狗在 CI/本机都可能被事件循环拖到 40ms 之后，等足两轮再断言
  await tick(150);
  assert.ok(synth.cancelled >= 2, "cancel should be called by the watchdog");
  assert.equal(tts.speakingId, null);
  assert.ok(events.unavailable.includes("stalled"));
});
