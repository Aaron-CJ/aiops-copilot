/* AIOps Copilot Service Worker：只缓存静态壳，绝不缓存 /api/*
 *
 * 离线诉求是"打开页面还能看到界面与提示"，而不是"离线继续对话"——
 * 会话与模型都在服务端，缓存 API 响应只会让用户看到过期数据，因此 API 一律走网络。
 * 壳资源采用网络优先、离线回退缓存：只要服务可达，首次刷新就拿到最新页面与脚本，
 * 不再出现不同浏览器/不同设备长期停在旧版本的问题；断网时仍可从缓存打开界面。
 */
const CACHE_VERSION = "aiops-chat-v344";
const SHELL = [
  "./",
  "./index.html",
  "./manifest.webmanifest",
  "./icon.svg",
  "./icon-maskable.svg",
  "./assets/app.css",
  "./assets/app.js",
  "./assets/api.js",
  "./assets/markdown.js",
  "./assets/tts.js",
];
const NETWORK_TIMEOUT_MS = 3500;

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches.open(CACHE_VERSION)
      // 逐个 add：任何一个壳资源 404/网络抖动不应让整个 install abort、
      // 把用户永久卡在旧版本上。失败项会在首次访问时由 fetch 回填。
      .then((cache) => Promise.allSettled(SHELL.map((asset) => cache.add(asset)))
        .then((results) => {
          const failed = results
            .map((result, index) => (result.status === "rejected" ? SHELL[index] : null))
            .filter(Boolean);
          if (failed.length) console.warn("[sw] 部分壳资源预缓存失败：", failed);
        }))
      .then(() => self.skipWaiting()),
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((key) => key !== CACHE_VERSION).map((key) => caches.delete(key))))
      .then(() => self.clients.claim()),
  );
});

// SW 脚本位于应用根目录：带 context-path 部署时形如 /app/sw.js，根部署时为 /sw.js
const BASE_PATH = self.location.pathname.replace(/sw\.js$/, "").replace(/\/$/, "");
const API_PREFIX = BASE_PATH + "/api/";
// 只允许白名单壳资源进缓存：/actuator、未来新增的非 /api 端点不能被“同源 GET 全缓存”
const SHELL_PATHS = new Set(SHELL.map((asset) => new URL(asset, self.registration.scope).pathname));

function fetchWithTimeout(request) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), NETWORK_TIMEOUT_MS);
  return fetch(request, { cache: "no-store", signal: controller.signal })
    .finally(() => clearTimeout(timer));
}

function putInCache(request, response) {
  if (!response || !response.ok || response.status !== 200) return;
  const copy = response.clone();
  caches.open(CACHE_VERSION)
    .then((cache) => cache.put(request, copy))
    .catch((error) => console.warn("[sw] 写入离线缓存失败：", error));
}

function cachedShell(request, fallbackUrl) {
  return caches.match(request, { ignoreSearch: true })
    .then((cached) => cached || (fallbackUrl ? caches.match(fallbackUrl, { ignoreSearch: true }) : undefined));
}

self.addEventListener("fetch", (event) => {
  const request = event.request;
  if (request.method !== "GET") return;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return;
  if (url.pathname.startsWith(API_PREFIX)) return; // 接口永远走网络

  // 页面导航：网络优先，拿到最新 index.html；离线或超时才回退缓存壳
  if (request.mode === "navigate") {
    event.respondWith(
      fetchWithTimeout(request)
        .then((response) => {
          putInCache(request, response);
          return response;
        })
        .catch(() => cachedShell(request, new URL("./index.html", self.registration.scope).href)
          .then((cached) => cached || Response.error())),
    );
    return;
  }

  // 非壳静态资源（包括 /actuator、任意新端点）一律走网络，不进缓存
  if (!SHELL_PATHS.has(url.pathname)) return;

  // 壳资源同样网络优先：服务端一更新，下一次加载立即生效；断网时再用缓存兜底
  event.respondWith(
    fetchWithTimeout(request)
      .then((response) => {
        putInCache(request, response);
        return response;
      })
      .catch(() => cachedShell(request)
        .then((cached) => cached || Response.error())),
  );
});