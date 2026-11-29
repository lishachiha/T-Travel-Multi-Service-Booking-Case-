(function () {
  const cfg = window.TTRAVEL_CONFIG;
  async function request(base, path, options = {}) {
    const response = await fetch(base + path, {
      ...options,
      headers: { ...(options.body ? { "Content-Type": "application/json" } : {}), ...(options.headers || {}) }
    });
    const text = await response.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (_) { data = text; }
    if (!response.ok) {
      const message = data && typeof data === "object"
        ? (data.message || data.error || data.detail)
        : null;
      const error = new Error(message || `HTTP ${response.status}`);
      error.status = response.status;
      throw error;
    }
    return data;
  }
  const api = {
    get: path => request(cfg.apiBaseUrl, path),
    post: (path, body) => request(cfg.apiBaseUrl, path, { method: "POST", body: JSON.stringify(body || {}) }),
    getMock: path => request(cfg.mockBaseUrl, path),
    postMock: (path, body) => request(cfg.mockBaseUrl, path, { method: "POST", body: JSON.stringify(body || {}) })
  };
  window.TTravelApi = api;
})();
