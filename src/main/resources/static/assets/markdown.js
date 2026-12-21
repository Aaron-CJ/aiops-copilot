/* 轻量 Markdown 渲染（零依赖，先转义再渲染，XSS 面收敛到白名单）
 *
 * 只支持对话里真正会出现的语法：代码块、行内代码、加粗、斜体、标题、无序/有序列表、
 * 引用、分隔线、http(s) 链接。所有原文先做 HTML 转义；链接只放行 http/https，
 * 不支持原始 HTML 直出——模型输出属于不可信内容。
 */

export function escapeHtml(value) {
  return String(value ?? "")
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#39;");
}

function renderInline(escaped) {
  return escaped
    // 行内三反引号（如“用 ```js foo()``` 就能跑通”）也是代码，不能当作围栏抽走
    .replace(/```([\w-]*)[ \t]*\n?([\s\S]*?)```/g, "<code>$2</code>")
    .replace(/`([^`]+)`/g, "<code>$1</code>")
    .replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>")
    .replace(/(^|[^*])\*([^*\n]+)\*/g, "$1<em>$2</em>")
    .replace(/~~([^~]+)~~/g, "<del>$1</del>")
    .replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g,
      '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>')
    .replace(/\u0000(\d+)\u0000/g, ""); // 防御：不能有块级占位符漏进行内
}

/**
 * @param {string} source 模型输出的原始文本（可能尚未闭合代码围栏）
 * @returns {string} 可安全插入 DOM 的 HTML
 */
export function renderMarkdown(source) {
  let text = String(source ?? "").replace(/\r\n?/g, "\n");
  if (!text.trim()) return "";
  // 模型有时会把整份 Markdown 报告包进 ```markdown 围栏，先剥掉外层围栏再按正文渲染
  const outerFence = text.trim().match(/^```(?:markdown|md)[ \t]*\n([\s\S]*?)\n?```[ \t]*$/i);
  if (outerFence) text = outerFence[1];

  const blocks = [];
  const stash = (lang, code) => {
    const id = blocks.length;
    blocks.push(`<pre class="code"><code data-lang="${escapeHtml(lang)}">${escapeHtml(code.replace(/\n$/, ""))}</code></pre>`);
    return `\u0000${id}\u0000`;
  };

  // 代码围栏先抽出来占位，避免内部内容被行内规则改写。
  // 围栏必须从行首开始且语言标记后跟换行——CommonMark 的 fenced code block 定义；
  // 否则 “用 ```js foo()``` 就能跑通” 这种行内三反引号会被误当块级围栏抽走，
  // 占位符再被行内规则清掉，整段代码从回答里消失。
  let withoutCode = text.replace(
    /^[ \t]{0,3}```([\w-]*)[ \t]*\n([\s\S]*?)^[ \t]{0,3}```[ \t]*$/gm,
    (_, lang, code) => stash(lang, code));
  // 未闭合围栏（流式截断）按到结尾处理；同样只认行首
  withoutCode = withoutCode.replace(
    /^[ \t]{0,3}```([\w-]*)[ \t]*\n([\s\S]*)$/m,
    (_, lang, code) => stash(lang, code));

  const lines = withoutCode.split("\n");
  const html = [];
  let list = null; // "ul" | "ol"
  let paragraph = [];

  const flushParagraph = () => {
    if (!paragraph.length) return;
    html.push(`<p>${paragraph.map(renderInline).join("<br>")}</p>`);
    paragraph = [];
  };
  const flushList = () => {
    if (!list) return;
    html.push(`</${list}>`);
    list = null;
  };

  for (const rawLine of lines) {
    const line = rawLine.trimEnd();
    if (!line.trim()) {
      flushParagraph();
      flushList();
      continue;
    }
    const codeRef = line.trim().match(/^\u0000(\d+)\u0000$/);
    if (codeRef) {
      flushParagraph();
      flushList();
      html.push(blocks[Number(codeRef[1])]);
      continue;
    }
    if (/^\s*(-{3,}|\*{3,}|_{3,})\s*$/.test(line)) {
      flushParagraph();
      flushList();
      html.push("<hr>");
      continue;
    }
    const heading = line.match(/^\s{0,3}(#{1,6})\s+(.*)$/);
    if (heading) {
      flushParagraph();
      flushList();
      const level = Math.min(6, heading[1].length);
      html.push(`<h${level}>${renderInline(escapeHtml(heading[2]))}</h${level}>`);
      continue;
    }
    const quote = line.match(/^\s{0,3}>\s?(.*)$/);
    if (quote) {
      flushParagraph();
      flushList();
      html.push(`<blockquote>${renderInline(escapeHtml(quote[1]))}</blockquote>`);
      continue;
    }
    const ordered = line.match(/^\s{0,3}(\d+)[.)、]\s+(.*)$/);
    if (ordered) {
      flushParagraph();
      if (list !== "ol") {
        flushList();
        list = "ol";
        html.push("<ol>");
      }
      html.push(`<li>${renderInline(escapeHtml(ordered[2]))}</li>`);
      continue;
    }
    const bullet = line.match(/^\s{0,3}[-*+]\s+(.*)$/);
    if (bullet) {
      flushParagraph();
      if (list !== "ul") {
        flushList();
        list = "ul";
        html.push("<ul>");
      }
      html.push(`<li>${renderInline(escapeHtml(bullet[1]))}</li>`);
      continue;
    }
    flushList();
    paragraph.push(escapeHtml(line));
  }
  flushParagraph();
  flushList();
  return html.join("");
}
