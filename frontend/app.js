(() => {
  "use strict";
  const $ = id => document.getElementById(id);
  const api = window.TTravelApi;
  const cfg = window.TTRAVEL_CONFIG;
  const providers = [
    { id: "flight", label: "Перелёт", icon: "✈" },
    { id: "hotel", label: "Отель", icon: "⌂" },
    { id: "insurance", label: "Страховка", icon: "＋" },
    { id: "transfer", label: "Трансфер", icon: "↗" }
  ];
  const modeOptions = [
    ["ok", "OK — штатная работа"], ["delay", "Delay — ответ с задержкой"],
    ["timeout", "Timeout — ответ позже таймаута"], ["duplicate", "Duplicate — повторная бронь"],
    ["error", "Error — ошибка сервера"], ["fail", "Fail — отказ поставщика"],
    ["fail-first", "Fail first — отказ первого варианта"], ["cancel-fail", "Cancel fail — ошибка отмены"]
  ];
  const orderLabels = {
    NEW: ["Заказ принят", "Заказ сохранён, ожидаем запуск процесса", "neutral"],
    IN_PROGRESS: ["Оформляем поездку", "Поставщики обрабатывают услуги", "progress"],
    AWAITING_DECISION: ["Нужно ваше решение", "Один из поставщиков не подтвердил услугу", "warning"],
    CONFIRMED: ["Поездка подтверждена", "Все выбранные услуги оформлены", "success"],
    COMPENSATING: ["Отменяем бронирования", "Выполняется компенсация уже созданных броней", "warning"],
    CANCELLED: ["Поездка отменена", "Заказ завершён", "neutral"],
    NEEDS_MANUAL: ["Нужна помощь", "Автоматически завершить процесс не удалось", "error"]
  };
  const stepLabels = {
    PENDING: ["Ожидает", "state-wait"], IN_PROGRESS: ["В обработке", "state-progress"],
    CONFIRMED: ["Подтверждено", "state-success"], FAILED: ["Ошибка", "state-error"],
    UNKNOWN: ["Уточняем статус", "state-wait"], EXCLUDED: ["Исключено", ""],
    COMPENSATING: ["Отменяем", "state-purple"], COMPENSATED: ["Отменено", "state-purple"],
    CANCEL_FAILED: ["Ошибка отмены", "state-error"]
  };
  const typeLabels = { FLIGHT: "Перелёт", HOTEL: "Отель", INSURANCE: "Страховка", TRANSFER: "Трансфер" };
  const money = n => `${Number(n || 0).toLocaleString("ru-RU")} ₽`;
  const escapeHtml = value => String(value == null ? "" : value).replace(/[&<>"']/g, ch => ({
    "&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"
  }[ch]));
  const uuid = () => (crypto && crypto.randomUUID) ? crypto.randomUUID() :
    "xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx".replace(/[xy]/g, c => {
      const r = Math.random() * 16 | 0; return (c === "x" ? r : (r & 3 | 8)).toString(16);
    });

  let activeOrderId = null;
  let lastRequest = null;
  let refreshTimer = null;
  let listTimer = null;
  let toastTimer = null;
  let lastRendered = null;
  let mockAvailable = false;

  function toast(message) {
    const el = $("toast"); el.textContent = message; el.hidden = false;
    clearTimeout(toastTimer); toastTimer = setTimeout(() => el.hidden = true, 4200);
  }
  function setConnection(ok) {
    const dot = document.querySelector(".live-dot");
    dot.classList.toggle("online", ok);
    $("connectionLabel").textContent = ok ? "Сервер доступен" : "Нет соединения с API";
  }
  function localDate(offsetDays) {
    const d = new Date(); d.setDate(d.getDate() + offsetDays);
    const y = d.getFullYear(), m = String(d.getMonth() + 1).padStart(2, "0"), day = String(d.getDate()).padStart(2, "0");
    return `${y}-${m}-${day}`;
  }
  $("dateFrom").value = localDate(14);
  $("dateTo").value = localDate(20);
  $("dateFrom").min = localDate(0); $("dateTo").min = $("dateFrom").value;
  $("dateFrom").addEventListener("change", () => { $("dateTo").min = $("dateFrom").value; if ($("dateTo").value < $("dateFrom").value) $("dateTo").value = $("dateFrom").value; });

  async function loadCatalogs() {
    const catalogMap = [["flightOption", "/catalog/flights"], ["hotelOption", "/catalog/hotels"]];
    for (const [selectId, path] of catalogMap) {
      const select = $(selectId);
      try {
        const items = await api.get(path);
        if (!Array.isArray(items) || !items.length) throw new Error("Каталог пуст");
        select.innerHTML = items.map(item =>
          `<option value="${Number(item.index)}">${escapeHtml(item.title)} · ${money(item.price)}</option>`
        ).join("");
      } catch (e) {
        select.innerHTML = `<option value="0">Каталог недоступен</option>`;
        toast(`Не удалось загрузить каталог (${path}): ${e.message}`);
      }
    }
  }

  async function createOrder(body, retry = false) {
    $("createButton").disabled = true;
    try {
      const order = await api.post("/orders", body);
      lastRequest = body;
      if (!order || !order.id) throw new Error("Сервер не вернул идентификатор заказа");
      showOrder(order.id);
      await loadOrders();
      toast(retry ? "Повтор выполнен с прежним clientRequestId." : "Заказ отправлен в оркестратор.");
    } catch (e) {
      toast(`Не удалось создать заказ: ${e.message}`);
    } finally { $("createButton").disabled = false; }
  }

  $("bookingForm").addEventListener("submit", e => {
    e.preventDefault();
    if ($("dateTo").value < $("dateFrom").value) return toast("Дата возвращения не может быть раньше даты вылета.");
    const body = {
      clientRequestId: uuid(),
      city: $("city").value.trim(),
      dateFrom: $("dateFrom").value,
      dateTo: $("dateTo").value,
      flightOption: Number($("flightOption").value || 0),
      hotelOption: Number($("hotelOption").value || 0),
      insurance: $("insurance").checked,
      transfer: $("transfer").checked
    };
    if (!body.city) return toast("Укажите город назначения.");
    createOrder(body);
  });

  async function loadOrders() {
    try {
      const items = await api.get("/orders");
      setConnection(true);
      const root = $("ordersList");
      if (!Array.isArray(items) || !items.length) {
        root.innerHTML = '<div class="empty-small">Пока нет созданных заказов.</div>'; return;
      }
      root.innerHTML = items.slice(0, 10).map(o => {
        const info = orderLabels[o.status] || [o.status || "Статус неизвестен", "", "neutral"];
        const selected = o.id === activeOrderId ? " active" : "";
        return `<button class="order-link${selected}" data-order-id="${escapeHtml(o.id)}">
          <span><strong>${escapeHtml(o.clientRequestId || String(o.id).slice(0, 8))}</strong><br><small>${escapeHtml(o.id)}</small></span>
          <span class="status-mini">${escapeHtml(info[0])}</span></button>`;
      }).join("");
    } catch (e) {
      setConnection(false);
      $("ordersList").innerHTML = '<div class="empty-small">Список недоступен. Проверьте, запущен ли backend на :8080.</div>';
    }
  }
  $("ordersList").addEventListener("click", e => {
    const btn = e.target.closest("[data-order-id]");
    if (btn) showOrder(btn.dataset.orderId);
  });
  $("reloadOrders").addEventListener("click", loadOrders);

  function showOrder(id) {
    activeOrderId = id;
    $("welcome").hidden = true; $("orderPanel").hidden = false;
    history.replaceState(null, "", `#${encodeURIComponent(id)}`);
    loadOrder();
  }
  async function loadOrder() {
    if (!activeOrderId) return;
    try {
      const order = await api.get(`/orders/${encodeURIComponent(activeOrderId)}`);
      lastRendered = order; setConnection(true); renderOrder(order);
    } catch (e) {
      setConnection(false);
      $("statusDescription").textContent = `Не удалось обновить заказ: ${e.message}`;
    }
  }

  function renderOrder(o) {
    const info = orderLabels[o.status] || [o.status || "Неизвестный статус", "Статус получен от сервера", "neutral"];
    $("orderId").textContent = o.id;
    $("orderTotal").textContent = money(o.total);
    $("orderStatus").textContent = info[0];
    $("statusDescription").textContent = info[1];
    $("statusBanner").className = `status-banner ${info[2]}`;
    const steps = Array.isArray(o.steps) ? o.steps : [];
    const confirmed = steps.filter(s => s.status === "CONFIRMED" || s.status === "EXCLUDED" || s.status === "COMPENSATED").length;
    $("stepsProgress").textContent = `${confirmed} из ${steps.length} завершено`;
    $("stepsList").innerHTML = steps.map(s => {
      const state = stepLabels[s.status] || [s.status || "Неизвестно", ""];
      const details = [s.optionTitle, s.price != null ? money(s.price) : null, s.providerRef].filter(Boolean).join(" · ");
      return `<div class="step">
        <div class="step-icon">${({FLIGHT:"✈",HOTEL:"⌂",INSURANCE:"＋",TRANSFER:"↗"})[s.type] || "•"}</div>
        <div class="step-main"><strong>${escapeHtml(typeLabels[s.type] || s.type || "Услуга")}</strong>
          <small>${escapeHtml(details || "Данные об услуге появятся после обработки")}</small>
          ${s.lastError ? `<small class="step-error">${escapeHtml(s.lastError)}</small>` : ""}
        </div><span class="step-state ${state[1]}">${escapeHtml(state[0])}</span></div>`;
    }).join("") || '<div class="empty-small">Этапы пока не появились.</div>';

    const events = Array.isArray(o.events) ? o.events : [];
    $("eventsList").innerHTML = events.length ? events.map(ev => {
      const dt = ev.ts ? new Date(ev.ts) : null;
      const time = dt && !Number.isNaN(dt.getTime()) ? dt.toLocaleString("ru-RU", { day:"2-digit", month:"2-digit", hour:"2-digit", minute:"2-digit", second:"2-digit" }) : "";
      return `<li><time>${escapeHtml(time)}</time><span>${escapeHtml(ev.event)}</span></li>`;
    }).join("") : '<li class="no-events">Событий пока нет.</li>';
    $("updatedAt").textContent = `Обновлено: ${new Date().toLocaleTimeString("ru-RU")}`;

    // В присланном orders-api.zip нет endpoint-ов decision/cancel/alternatives.
    const pending = o.pendingDecision;
    $("decisionBox").innerHTML = pending ? `<div class="decision-card">
      <h3>${escapeHtml(pending.message || "Требуется решение по услуге")}</h3>
      <p>Выберите доступную замену, исключите дополнительную услугу или отмените оформление.</p>
      <div id="alternativesBox" class="empty-small">Загружаем варианты замены…</div>
      <div class="decision-actions">
        ${(pending.actions || []).includes("EXCLUDE") ? '<button class="btn btn-secondary" data-decision="EXCLUDE">Продолжить без услуги</button>' : ""}
        <button class="btn btn-ghost" id="decisionRefresh">Обновить</button>
      </div>
    </div>` : "";
    const cancellable = ["NEW", "IN_PROGRESS", "AWAITING_DECISION"].includes(o.status);
    $("cancelOrder").hidden = !cancellable;
    $("cancelOrder").disabled = false;
    $("cancelOrder").title = "Отменить заказ с компенсацией уже созданных броней";
    $("capabilityNote").textContent = "Подключены API каталога, создания и чтения заказов, получения альтернатив, принятия решения и отмены. Отмена выполняется оркестратором с компенсацией уже созданных бронирований.";
    if (pending) loadAlternatives(pending);
  }
  $("refreshOrder").addEventListener("click", loadOrder);
  $("copyOrderId").addEventListener("click", async () => {
    if (!activeOrderId) return;
    try { await navigator.clipboard.writeText(activeOrderId); toast("ID заказа скопирован."); }
    catch (_) { toast("Не удалось скопировать ID автоматически."); }
  });
  async function loadAlternatives(pending) {
    const target = $("alternativesBox");
    if (!target || !pending.orderStepId) return;
    try {
      const options = await api.get(`/orders/${encodeURIComponent(activeOrderId)}/alternatives?order_step_id=${encodeURIComponent(pending.orderStepId)}`);
      if (!Array.isArray(options) || !options.length) {
        target.innerHTML = '<div class="empty-small">Подходящих замен нет.</div>'; return;
      }
      target.innerHTML = options.map(option => `<div class="mock-item" style="margin:8px 0;background:#fff">
        <span><b style="font-size:12px">${escapeHtml(option.title)}</b><br><small class="muted">${money(option.price)} · новый итог ${money(option.newTotal)}</small></span>
        <button class="btn btn-primary" data-replace-option="${Number(option.option)}">Выбрать</button>
      </div>`).join("");
    } catch (e) {
      target.innerHTML = `<div class="empty-small">Не удалось получить альтернативы: ${escapeHtml(e.message)}</div>`;
    }
  }
  async function sendDecision(body) {
    try {
      await api.post(`/orders/${encodeURIComponent(activeOrderId)}/decision`, body);
      toast("Решение принято. Оркестратор продолжит оформление.");
      await loadOrder();
    } catch (e) { toast(`Не удалось отправить решение: ${e.message}`); }
  }
  $("cancelOrder").addEventListener("click", async () => {
    if (!activeOrderId || !confirm("Отменить поездку? Оркестратор начнёт отмену уже созданных броней.")) return;
    try {
      await api.post(`/orders/${encodeURIComponent(activeOrderId)}/cancel`, {});
      toast("Запрос на отмену принят. Выполняется компенсация бронирований.");
      await loadOrder();
    } catch (e) { toast(`Не удалось отменить заказ: ${e.message}`); }
  });
  $("decisionBox").addEventListener("click", e => {
    if (e.target.id === "decisionRefresh") loadOrder();
    const option = e.target.closest("[data-replace-option]");
    if (option) sendDecision({ action: "REPLACE", stepType: lastRendered?.pendingDecision?.stepType, option: Number(option.dataset.replaceOption) });
    const exclude = e.target.closest('[data-decision="EXCLUDE"]');
    if (exclude) sendDecision({ action: "EXCLUDE", stepType: lastRendered?.pendingDecision?.stepType });
  });

  function buildMockPanel() {
    $("mockModes").innerHTML = providers.map(p => `<div class="mock-item">
      <label for="mode-${p.id}">${p.label}</label>
      <select id="mode-${p.id}" data-provider="${p.id}">${modeOptions.map(([v, label]) => `<option value="${v}">${label}</option>`).join("")}</select>
    </div>`).join("");
    $("mockModes").addEventListener("change", async e => {
      const provider = e.target.dataset.provider;
      if (!provider) return;
      try {
        await api.postMock(`/mock/${provider}/admin/mode`, { mode: e.target.value });
        toast(`Режим «${providers.find(p => p.id === provider).label}» обновлён.`);
      } catch (err) { toast(`Не удалось изменить режим мок-сервера: ${err.message}`); }
    });
  }
  async function loadMockModes() {
    try {
      const modes = await api.getMock("/mock/admin/modes");
      providers.forEach(p => { const el = $(`mode-${p.id}`); if (el) el.value = modes[p.id] || "ok"; });
      mockAvailable = true; $("mockHint").textContent = "Мок-сервер подключён.";
    } catch (_) {
      mockAvailable = false; $("mockHint").textContent = "Мок-сервер недоступен на :8081.";
    }
  }
  $("resetMocks").addEventListener("click", async () => {
    try { await api.postMock("/mock/admin/reset", {}); await loadMockModes(); toast("Режимы и тестовые бронирования мок-сервера сброшены."); }
    catch (e) { toast(`Не удалось сбросить моки: ${e.message}`); }
  });
  $("retryRequest").addEventListener("click", () => {
    if (!lastRequest) return toast("Сначала создайте заказ.");
    createOrder(lastRequest, true);
  });

  buildMockPanel();
  loadCatalogs();
  loadMockModes();
  loadOrders();
  const hashId = decodeURIComponent(location.hash.slice(1));
  if (hashId) showOrder(hashId);
  refreshTimer = setInterval(loadOrder, cfg.refreshIntervalMs);
  listTimer = setInterval(loadOrders, cfg.listRefreshIntervalMs);
  window.addEventListener("beforeunload", () => { clearInterval(refreshTimer); clearInterval(listTimer); });
})();
