// 轻量 Markdown 渲染（assets/markdown.js）回归测试：
//   node --test src/test/frontend/markdown.test.mjs
import { test } from "node:test";
import assert from "node:assert/strict";
import { renderMarkdown, escapeHtml } from "../../main/resources/static/assets/markdown.js";

test("行内三反引号是行内代码，不会被当成块级围栏抽走", () => {
  const html = renderMarkdown("用 ```js console.log(1)``` 就能跑通。");
  assert.ok(html.includes("<code>console.log(1)</code>"), html);
  assert.ok(html.includes("就能跑通"), html);
  assert.ok(!html.includes("<pre"), "行内三反引号不是 fenced code block");
});

test("行首围栏仍渲染为 pre/code，并转义代码内容", () => {
  const html = renderMarkdown("```html\n<script>alert(1)</script>\n```");
  assert.ok(html.startsWith('<pre class="code"><code data-lang="html">&lt;script&gt;'), html);
  assert.ok(!html.includes("<script>"), "代码内容必须转义");
});

test("未闭合的行首围栏按到结尾处理（流式截断）", () => {
  const html = renderMarkdown("```bash\nnpm install");
  assert.ok(html.includes("npm install"), html);
  assert.ok(html.includes('data-lang="bash"'), html);
});

test("普通 Markdown 结构仍然可用：标题/列表/引用/加粗/链接", () => {
  const html = renderMarkdown("## 标题\n- **重点**\n> 引用 [官网](https://example.com)");
  assert.ok(html.includes("<h2>标题</h2>"), html);
  assert.ok(html.includes("<ul><li><strong>重点</strong></li></ul>"), html);
  assert.ok(html.includes("<blockquote>引用 <a href=\"https://example.com\" target=\"_blank\" rel=\"noopener noreferrer\">官网</a></blockquote>"), html);
});

test("原始 HTML 与 javascript: 链接不会直出", () => {
  const html = renderMarkdown('<img src=x onerror=alert(1)> [点我](javascript:alert(1))');
  assert.ok(html.includes("&lt;img"), html);
  assert.ok(!html.includes("<img"), html);
  assert.ok(!html.includes('href="javascript:'), html);
  assert.equal(escapeHtml("<\"'>"), "&lt;&quot;&#39;&gt;");
});
