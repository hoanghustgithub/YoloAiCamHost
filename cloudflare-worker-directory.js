/**
 * Free Cloudflare Worker Cloud Directory for YOLO AI Cam (DMSS-style UID lookup).
 * Deploy on https://dash.cloudflare.com -> Workers & Pages -> Create Worker,
 * bind a KV namespace named `YCAM_KV` (optional, falls back to in-memory per-edge isolate).
 */
const memStore = new Map();

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const match = url.pathname.match(/^\/devices\/([A-Za-z0-9_-]+)\.json$/);
    if (!match) {
      return new Response("YOLO AI Cam Directory OK", { status: 200 });
    }
    const id = match[1];
    if (request.method === "PUT" || request.method === "POST") {
      const body = await request.text();
      if (env.YCAM_KV) {
        await env.YCAM_KV.put(id, body, { expirationTtl: 86400 });
      } else {
        memStore.set(id, body);
      }
      return new Response(body, { status: 200, headers: { "Content-Type": "application/json" } });
    }
    if (request.method === "GET") {
      const data = env.YCAM_KV ? await env.YCAM_KV.get(id) : memStore.get(id);
      if (!data) return new Response("{}", { status: 404 });
      return new Response(data, { status: 200, headers: { "Content-Type": "application/json" } });
    }
    return new Response("Method Not Allowed", { status: 405 });
  }
};
