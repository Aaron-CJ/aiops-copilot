/* AIOps Copilot API 客户端
 *
 * 约定：除 SSE 流之外的所有请求都走 Authorization 请求头；只有 EventSource 无法设置
 * 请求头时才用 ?token=，与服务端白名单（会话流 /api/chat/conversations/{id}/stream 与
 * 资产流 /api/chat/assets/stream）保持一致。
 *
 * 服务端统一返回 { code, message, data }，HTTP 状态码不承载业务语义：
 * 这里把 code !== 200 一律转成带 code 的 ApiError，让 UI 能区分 401/404/409。
 */

const TOKEN_KEY = "aiops.chat.token";
// localStorage 不可用时（隐私模式/配额异常）退化为本次页面会话内的内存态
let memoryToken = "";

export class ApiError extends Error {
  constructor(code, message) {
    super(message);
    this.name = "ApiError";
    this.code = code;
  }
}

export function getToken() {
  try { return localStorage.getItem(TOKEN_KEY) || memoryToken; } catch { return memoryToken; }
}

export function setToken(token) {
  memoryToken = token || "";
  try {
    if (token) localStorage.setItem(TOKEN_KEY, token);
    else localStorage.removeItem(TOKEN_KEY);
  } catch { /* 隐私模式下 localStorage 不可用，退化为本次会话内存态 */ }
}

async function request(path, options = {}) {
  const headers = { Accept: "application/json" };
  if (options.body !== undefined) headers["Content-Type"] = "application/json";
  const token = getToken();
  if (token) headers.Authorization = "Bearer " + token;

  let response;
  try {
    response = await fetch(path, {
      method: options.method || "GET",
      headers,
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
      signal: options.signal,
    });
  } catch (error) {
    if (error && error.name === "AbortError") throw error;
    throw new ApiError(0, "无法连接到服务，请确认后端已启动");
  }

  if (response.status === 401 || response.status === 403) {
    // 统一归为 401：HTTP 层的 401/403 是鉴权失败；业务级 403 走 HTTP 200 + body code=403，
    // 不能被 UI 当成"令牌错误"弹设置框。
    throw new ApiError(401, "没有访问权限，请在“系统设置”里填写正确的令牌");
  }

  let payload;
  try {
    payload = await response.json();
  } catch {
    throw new ApiError(response.status, `服务响应异常（状态码 ${response.status}），请稍后重试`);
  }
  if (!payload || payload.code !== 200) {
    throw new ApiError(payload?.code ?? response.status, payload?.message || "请求失败");
  }
  return payload.data;
}

/** EventSource 专用：令牌只能放查询参数，与服务端 allowed 路径白名单对齐 */
export function streamUrl(conversationId) {
  const token = getToken();
  const base = `/api/chat/conversations/${encodeURIComponent(conversationId)}/stream`;
  return token ? `${base}?token=${encodeURIComponent(token)}` : base;
}

/** 资产失效流：助手头像通过这条 SSE 推送版本号，不轮询、不传图片字节。 */
export function assetStreamUrl() {
  const token = getToken();
  const base = "/api/chat/assets/stream";
  return token ? `${base}?token=${encodeURIComponent(token)}` : base;
}

/** 上传文件不能走 request()：FormData 不能手动设 Content-Type（boundary 由浏览器生成） */
async function upload(path, file, fields = {}) {
  const headers = { Accept: "application/json" };
  const token = getToken();
  if (token) headers.Authorization = "Bearer " + token;
  const body = new FormData();
  body.append("file", file);
  for (const [key, value] of Object.entries(fields)) {
    if (value !== undefined && value !== null) body.append(key, value);
  }

  let response;
  try {
    response = await fetch(path, { method: "POST", headers, body });
  } catch {
    throw new ApiError(0, "无法连接到服务，请确认后端已启动");
  }
  if (response.status === 401 || response.status === 403) {
    // 统一归为 401：HTTP 层的 401/403 是鉴权失败；业务级 403 走 HTTP 200 + body code=403，
    // 不能被 UI 当成"令牌错误"弹设置框。
    throw new ApiError(401, "没有访问权限，请在“系统设置”里填写正确的令牌");
  }

  let payload;
  try {
    payload = await response.json();
  } catch {
    throw new ApiError(response.status, `服务响应异常（状态码 ${response.status}），请稍后重试`);
  }
  if (!payload || payload.code !== 200) {
    throw new ApiError(payload?.code ?? response.status, payload?.message || "上传失败");
  }
  return payload.data;
}

/** 图片读取：同样走 Authorization 头，拿到二进制后由调用方转成 blob URL。
 *  URL 已带版本号，使用浏览器默认缓存：版本不变不会反复下载原图，版本变了 URL 也变了。
 */
async function fetchBlob(path, notFoundMessage = "图片不存在") {
  const headers = { Accept: "image/*" };
  const token = getToken();
  if (token) headers.Authorization = "Bearer " + token;

  let response;
  try {
    response = await fetch(path, { headers, cache: "default" });
  } catch {
    throw new ApiError(0, "无法连接到服务，请确认后端已启动");
  }
  if (response.status === 401 || response.status === 403) {
    throw new ApiError(401, "没有访问权限，请在“系统设置”里填写正确的令牌");
  }
  if (!response.ok) {
    throw new ApiError(response.status, response.status === 404 ? notFoundMessage : "图片加载失败");
  }
  return response.blob();
}

export const api = {
  updateConversationDeep: (conversationId, deep) => request(
    `/api/chat/conversations/${encodeURIComponent(conversationId)}/deep`,
    { method: "PUT", body: { deep: Boolean(deep) } },
  ),

  assistantAvatarsMeta: () => request("/api/chat/assistant/avatars/meta"),
  assistantAvatarBlob: async (mode, version) => {
    const params = new URLSearchParams();
    if (version) params.set("v", version);
    return fetchBlob(
      `/api/chat/assistant/avatars/${encodeURIComponent(mode)}${params.toString() ? `?${params.toString()}` : ""}`,
      "助手头像不存在",
    );
  },
  uploadAssistantAvatar: (mode, file) => upload(`/api/chat/assistant/avatars/${encodeURIComponent(mode)}`, file),
  deleteAssistantAvatar: (mode) => request(`/api/chat/assistant/avatars/${encodeURIComponent(mode)}`, { method: "DELETE" }),

  listConversations: () => request("/api/chat/conversations"),
  createConversation: (body) => request("/api/chat/conversations", { method: "POST", body }),
  getConversation: (id) => request(`/api/chat/conversations/${encodeURIComponent(id)}`),
  touchConversation: (id) => request(`/api/chat/conversations/${encodeURIComponent(id)}/touch`, { method: "POST" }),
  deleteConversation: (id) => request(`/api/chat/conversations/${encodeURIComponent(id)}`, { method: "DELETE" }),

  sendMessage: (id, message) => request(`/api/chat/conversations/${encodeURIComponent(id)}/messages`, {
    method: "POST", body: { message },
  }),
  stop: (id) => request(`/api/chat/conversations/${encodeURIComponent(id)}/stop`, { method: "POST" }),
  regenerate: (id) => request(`/api/chat/conversations/${encodeURIComponent(id)}/regenerate`, { method: "POST" }),
  truncateFrom: (id, messageId) => request(
    `/api/chat/conversations/${encodeURIComponent(id)}/messages/${encodeURIComponent(messageId)}/truncate`,
    { method: "POST" },
  ),

  dashboardOverview: () => request("/api/dashboard/overview"),
  healthCheck: () => request("/api/health/check"),
  rebuildKnowledge: () => request("/api/ai/ingest", { method: "POST" }),
  listKnowledgeDocuments: () => request("/api/ai/knowledge/documents"),
  createKnowledgeDocument: (body) => request("/api/ai/knowledge/documents", { method: "POST", body }),
  uploadKnowledgeDocument: (file, fields = {}) => upload("/api/ai/knowledge/documents/upload", file, fields),
  deleteKnowledgeDocument: (id) => request(
    `/api/ai/knowledge/documents/${encodeURIComponent(id)}`,
    { method: "DELETE" },
  ),

  listDiagnosis: (limit = 30) => request(`/api/diagnosis?limit=${encodeURIComponent(limit)}`),
  submitDiagnosis: (message = "") => {
    const params = new URLSearchParams();
    if (message) params.set("message", message);
    const query = params.toString();
    return request(`/api/diagnosis${query ? `?${query}` : ""}`, { method: "POST" });
  },
  submitDiagnosisFeedback: (taskId, verdict, note = "") => request(
    `/api/diagnosis/${encodeURIComponent(taskId)}/feedback`,
    { method: "POST", body: { verdict, note } },
  ),
  diagnosisFeedbackSummary: () => request("/api/diagnosis/feedback/summary"),
};
