(function () {
  "use strict";

  const hasNative = typeof window.MeterCheck !== "undefined";
  const LOCAL_PREFIX = "https://app.local";

  // Fallback in-memory mock strictly for desktop preview / Playwright layout checks
  const mockApi = createMockApi();
  const api = hasNative ? window.MeterCheck : mockApi;

  const state = {
    view: "home",
    districtId: null,
    districtName: "",
    filter: "all",
    typeFilter: "",
    wsQuery: "",
    stage: {
      pagesScanned: 0,
      added: 0,
      deduped: 0,
      conflicts: 0,
      dominantPrefix: "",
      qualityHint: "",
      cloudSummary: "",
      scientificCount: 0,
      scientificSamples: [],
      districtCounts: {},
      previewPath: "",
      bands: { assetMinX: 0.1, assetMaxX: 0.65, accountMinX: -1, accountMaxX: -1, addressMinX: -1, addressMaxX: -1 },
      rows: []
    },
    batchSkipMode: false,
    batchSelectedIds: new Set(),
    boxGroupMode: false,
    passedExpanded: false,
    cachedTags: ["疑似串台区", "新换未入账", "拆表未归档", "表位空", "条码破损手录", "找不到/进不去", "表箱锁死"],
    lastActiveModalMeter: null
  };
  const SKIP_REASONS = ["偏远未去", "熟户确认在位", "季节性抽水/鱼塘", "改日补扫", "门锁/无人"];

  const $ = (id) => document.getElementById(id);
  const esc = (s) => String(s == null ? "" : s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", "\"": "&quot;", "'": "&#39;" }[c]));

  function formatAsset(no) {
    const s = String(no || "");
    if (s.length !== 22) return s;
    return `${s.slice(0,4)} ${s.slice(4,8)} ${s.slice(8,12)} ${s.slice(12,16)} ${s.slice(16,20)} ${s.slice(20,22)}`;
  }

  function renderHighlightedAsset(asset, indicesCsv, cssClass) {
    const s = String(asset || "");
    const mark = new Set(String(indicesCsv || "").split(",").filter(Boolean).map(Number));
    let html = "";
    for (let i = 0; i < s.length; i++) {
      if (s.length === 22 && (i === 4 || i === 8 || i === 12 || i === 16 || i === 20)) html += " ";
      const ch = esc(s[i]);
      html += mark.has(i) ? `<span class="${cssClass}">${ch}</span>` : ch;
    }
    return html;
  }

  function fmtTime(ms) {
    if (!ms || ms <= 0) return "";
    const d = new Date(ms);
    const p = (n) => String(n).padStart(2, "0");
    return `${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
  }

  function fmtBytes(b) {
    if (!b || b < 1024) return (b || 0) + " B";
    if (b < 1024 * 1024) return (b / 1024).toFixed(1) + " KB";
    return (b / (1024 * 1024)).toFixed(2) + " MB";
  }

  let toastTimer = null;
  function toast(msg, opts) {
    if (window.TSUI && typeof window.TSUI.toast === "function") {
      window.TSUI.toast(msg, opts);
      return;
    }
    const el = $("toast");
    el.textContent = msg;
    el.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { el.hidden = true; }, 2400);
  }

  function cropUrl(name) { return name ? (hasNative ? `${LOCAL_PREFIX}/crops/${encodeURIComponent(name)}` : name) : ""; }
  function photoUrl(name) { return name ? (hasNative ? `${LOCAL_PREFIX}/photos/${encodeURIComponent(name)}` : name) : ""; }
  function tmpUrl(name) { return name ? (hasNative ? `${LOCAL_PREFIX}/tmp/${encodeURIComponent(name)}` : name) : ""; }

  // ===================== NAVIGATION =====================

  function navigate(view) {
    state.view = view;
    document.querySelectorAll(".view").forEach((v) => v.classList.remove("active"));
    $(`view-${view}`).classList.add("active");

    document.querySelectorAll(".nav-item").forEach((n) => n.classList.toggle("active", n.dataset.nav === view));
    const showNav = view === "home" || view === "settings";
    $("bottomNav").hidden = !showNav;
    $("homeFabBar").hidden = view !== "home";
    $("importCommitBar").hidden = view !== "import" || state.stage.rows.length === 0;
    $("importCommitBar").classList.toggle("no-nav", !showNav);
    $("wsActionBar").hidden = view !== "workspace" || state.batchSkipMode;
    $("wsActionBar").classList.toggle("no-nav", !showNav);
    $("batchSkipBar").hidden = view !== "workspace" || !state.batchSkipMode;
    $("btnBack").hidden = showNav;

    const actions = $("topActions");
    actions.innerHTML = "";

    if (view === "home") {
      $("topTitle").textContent = "台区核表";
      $("topSub").textContent = "电能表速查 · 独立台区盘点";
      const btnHome = document.createElement("button");
      btnHome.className = "top-chip-btn";
      btnHome.textContent = "返回速查";
      btnHome.onclick = () => { if (typeof api.closeMeterCheck === "function") api.closeMeterCheck(); };
      actions.appendChild(btnHome);
      try {
        const cfg = JSON.parse(api.getSettings() || "{}");
        $("homeShieldText").textContent = cfg.cloudReady
          ? "百度云高精度识图在线 · 核对台账本地存储"
          : "核心台账本地存储 · 可在设置中按需开启百度云识图";
      } catch (e) {}
      renderHome();
    } else if (view === "settings") {
      $("topTitle").textContent = "设置与权限体检";
      $("topSub").textContent = "本机存储 · 可选百度云复核";
      renderSettings();
    } else if (view === "import") {
      $("topTitle").textContent = "导入台账";
      $("topSub").textContent = state.districtName || "拍屏幕自动识别并去重";
      syncOcrEngineToggle();
      renderImportStage();
    } else if (view === "workspace") {
      $("topTitle").textContent = state.districtName || "核对工作台";
      $("topSub").textContent = "国网 22 位资产号核对";
      const btnExp = document.createElement("button");
      btnExp.className = "top-chip-btn";
      btnExp.textContent = "导出";
      btnExp.onclick = () => navigate("export");
      actions.appendChild(btnExp);
      renderWorkspace();
    } else if (view === "export") {
      $("topTitle").textContent = "导出核对报告";
      $("topSub").textContent = state.districtName || "";
      renderExport();
    }
    $("mainScroll").scrollTop = 0;
  }

  window.onAndroidBack = function () {
    if (!$("lightbox").hidden) { $("lightbox").hidden = true; return true; }
    if (!$("modalBackdrop").hidden) { closeModal(); return true; }
    if (state.view === "export" || state.view === "import") { navigate("workspace"); return true; }
    if (state.view === "workspace" || state.view === "settings") { navigate("home"); return true; }
    return false;
  };

  window.onAppResume = function () {
    if (state.view === "workspace") renderWorkspace();
    else if (state.view === "home") renderHome();
    else if (state.view === "settings") renderSettings();
  };

  $("btnBack").onclick = () => window.onAndroidBack();
  document.querySelectorAll(".nav-item").forEach((b) => {
    b.onclick = () => navigate(b.dataset.nav);
  });

  // ===================== SCREEN 1: HOME =====================

  function renderHome() {
    let list = [];
    try { list = JSON.parse(api.listDistricts() || "[]"); } catch (e) {}
    $("districtCountLabel").textContent = `${list.length} 个`;
    const box = $("districtList");
    box.innerHTML = "";
    $("homeEmpty").hidden = list.length > 0;
    $("homeFabBar").hidden = state.view !== "home" || list.length === 0;

    list.forEach((d) => {
      const st = d.stats || {};
      const total = st.total || 0;
      const matched = st.matched || 0;
      const skipped = st.skipped || 0;
      const realPct = total > 0 ? Math.round((matched * 100) / total) : 0;
      const skipPct = total > 0 ? Math.round((skipped * 100) / total) : 0;
      const card = document.createElement("div");
      card.className = "card dist-card";
      card.innerHTML = `
        <div class="dist-head">
          <div>
            <div class="dist-name">${esc(d.name)}</div>
            ${d.note ? `<div class="dist-note">${esc(d.note)}</div>` : ""}
          </div>
          <span class="badge ${realPct === 100 && total > 0 ? "green" : ""}">实扫 ${realPct}%</span>
        </div>
        <div class="progress-track">
          <div class="progress-fill" style="width:${realPct}%"></div>
          <div class="progress-fill skip" style="width:${Math.min(100 - realPct, skipPct)}%"></div>
        </div>
        <div class="badge-row">
          <span class="badge">台账 ${total}</span>
          <span class="badge green">已实扫 ${matched}</span>
          ${skipped > 0 ? `<span class="badge indigo">免扫 ${skipped}</span>` : ""}
          <span class="badge ${(st.unverified || 0) > 0 ? "amber" : ""}">未扫 ${st.unverified || 0}</span>
          ${(st.unvPv || 0) > 0 ? `<span class="badge pv">☀ 未扫光伏 ${st.unvPv}</span>` : ""}
          ${(st.suspect || 0) > 0 ? `<span class="badge amber">疑似 ${st.suspect}</span>` : ""}
          ${(st.extraTotal || 0) > 0 ? `<span class="badge red">多出/串台 ${st.extraTotal}</span>` : ""}
        </div>
        <div class="dist-actions">
          <button class="btn primary sm flex1" data-act="scan">📷 连扫</button>
          <button class="btn outline sm" data-act="import">导入</button>
          <button class="btn ghost sm" data-act="export">导出</button>
          <button class="btn ghost sm danger-text" data-act="del">删除</button>
        </div>
      `;
      card.onclick = (e) => {
        const actBtn = e.target.closest("[data-act]");
        state.districtId = d.id;
        state.districtName = d.name;
        if (actBtn) {
          e.stopPropagation();
          const act = actBtn.dataset.act;
          if (act === "scan") {
            if (total === 0) { toast("请先导入本台区电表资产号"); navigate("import"); }
            else api.startScanner(d.id, d.name);
          } else if (act === "import") {
            api.resetOcrStage();
            resetStageState();
            navigate("import");
          } else if (act === "export") {
            navigate("export");
          } else if (act === "del") {
            openConfirm("删除台区", `确定删除【${d.name}】及其全部台账与照片？删除后无法恢复。`, "确认删除", () => {
              api.deleteDistrict(d.id);
              toast("已删除");
              renderHome();
            }, true);
          }
          return;
        }
        state.filter = "all";
        state.typeFilter = "";
        state.wsQuery = "";
        $("wsSearchInput").value = "";
        navigate("workspace");
      };
      box.appendChild(card);
    });
  }

  function openNewDistrictModal() {
    openModal("新建台区", `
      <label class="field-label">台区名称（必填）</label>
      <input id="mDistName" class="field-input" placeholder="例：东苑小区3号公变台区" maxlength="40" />
      <label class="field-label">备注（可选）</label>
      <input id="mDistNote" class="field-input" placeholder="例：1~6号楼表箱" maxlength="80" />
    `, [
      { label: "取消", cls: "ghost", onClick: closeModal },
      { label: "创建并导入台账", cls: "primary", onClick: () => {
        const name = ($("mDistName").value || "").trim();
        if (!name) { toast("请输入台区名称"); return; }
        const note = ($("mDistNote").value || "").trim();
        const id = api.createDistrict(name, note);
        state.districtId = Number(id);
        state.districtName = name;
        api.resetOcrStage();
        resetStageState();
        closeModal();
        navigate("import");
      }}
    ]);
    setTimeout(() => $("mDistName") && $("mDistName").focus(), 100);
  }

  $("btnNewDistrict").onclick = openNewDistrictModal;
  $("btnEmptyCreate").onclick = openNewDistrictModal;

  $("globalSearchInput").oninput = () => {
    const q = $("globalSearchInput").value.trim();
    $("globalSearchClear").hidden = !q;
    const resBox = $("globalSearchResults");
    if (!q) { resBox.hidden = true; resBox.innerHTML = ""; return; }
    let hits = [];
    try { hits = JSON.parse(api.globalSearch(q) || "[]"); } catch (e) {}
    resBox.hidden = false;
    if (hits.length === 0) {
      resBox.innerHTML = `<div class="card muted small center-text">所有已导入台区中均未搜到“${esc(q)}”</div>`;
      return;
    }
    resBox.innerHTML = hits.map((m) => {
      const stLbl = m.status === "MATCHED" ? "已实扫" : (m.status === "SKIPPED" ? "偏远免扫" : "未核对");
      const stCls = m.status === "MATCHED" ? "green" : (m.status === "SKIPPED" ? "indigo" : "amber");
      return `
      <div class="card meter-card ${m.status === "MATCHED" ? "matched" : (m.status === "SKIPPED" ? "skipped" : "")}" data-did="${m.districtId}" data-dname="${esc(m.districtName)}" data-q="${esc(m.assetNo.slice(-6))}">
        <div class="row-between">
          <span class="badge">${esc(m.districtName)}</span>
          <span class="badge ${stCls}">${stLbl}</span>
        </div>
        <div class="asset-mono mt8">${esc(formatAsset(m.assetNo))}</div>
        <div class="meta-line">${m.customerName ? esc(m.customerName) + " · " : ""}${m.accountNo ? "户号 " + esc(m.accountNo) + " · " : ""}${esc(m.address || "无地址")}</div>
      </div>`;
    }).join("");
    resBox.querySelectorAll(".card").forEach((el) => {
      el.onclick = () => {
        state.districtId = Number(el.dataset.did);
        state.districtName = el.dataset.dname;
        state.filter = "all";
        state.wsQuery = el.dataset.q;
        $("wsSearchInput").value = el.dataset.q;
        navigate("workspace");
      };
    });
  };
  $("globalSearchClear").onclick = () => {
    $("globalSearchInput").value = "";
    $("globalSearchInput").oninput();
  };

  // ===================== SCREEN 2: IMPORT & OCR REVIEW =====================

  function resetStageState() {
    state.stage = {
      pagesScanned: 0, added: 0, deduped: 0, conflicts: 0,
      dominantPrefix: "", qualityHint: "", cloudSummary: "",
      scientificCount: 0, scientificSamples: [], districtCounts: {}, previewPath: "",
      bands: { assetMinX: 0.1, assetMaxX: 0.65, accountMinX: -1, accountMaxX: -1, addressMinX: -1, addressMaxX: -1 },
      rows: []
    };
    state.passedExpanded = false;
  }

  document.querySelectorAll("#importTabs .seg-tab").forEach((btn) => {
    btn.onclick = () => {
      document.querySelectorAll("#importTabs .seg-tab").forEach((b) => b.classList.remove("active"));
      btn.classList.add("active");
      const t = btn.dataset.tab;
      $("panel-ocr").hidden = t !== "ocr";
      $("panel-file").hidden = t !== "file";
      $("panel-paste").hidden = t !== "paste";
    };
  });

  $("btnCaptureOcr").onclick = () => api.captureOcrPhoto();
  $("btnPickOcr").onclick = () => api.pickOcrImages();
  $("btnPickTableFile").onclick = () => api.pickTableFile();

  function syncOcrEngineToggle() {
    let mode = "local";
    try {
      const cfg = JSON.parse(api.getSettings() || "{}");
      mode = cfg.ocrEngineMode || (cfg.cloudFullMode ? "cloud" : "local");
    } catch (e) {}
    document.querySelectorAll("#ocrEngineToggle .tool-chip").forEach((b) => {
      b.classList.toggle("active", b.dataset.eng === mode);
      b.onclick = () => {
        const want = b.dataset.eng || "local";
        if (want !== "local") {
          const cfg = JSON.parse(api.getSettings() || "{}");
          if (!cfg.cloudReady) { toast("请先在「设置」中开启百度云 OCR 并填写 Key"); navigate("settings"); return; }
        }
        if (typeof api.setOcrEngineMode === "function") api.setOcrEngineMode(want);
        else if (typeof api.setCloudFullMode === "function") api.setCloudFullMode(want !== "local");
        syncOcrEngineToggle();
        const msg = want === "table"
          ? "已切为：百度表格V2（按黑线格网精确分列）"
          : (want === "cloud" ? "已切为：全页百度高精度（每页仅耗 1 次）" : "已切为：本地初筛 + 异常切片云复核");
        toast(msg);
      };
    });
  }

  $("btnParsePaste").onclick = () => {
    const text = $("pasteTextarea").value || "";
    if (!text.trim()) { toast("请先粘贴内容"); return; }
    try {
      const res = JSON.parse(api.parsePastedText(text) || "{}");
      if (res.error) { toast("解析失败：" + res.error); return; }
      applyOcrResult(res);
      $("pasteTextarea").value = "";
      toast(`已解析 ${res.added || 0} 条，自动去重 ${res.deduped || 0} 条`);
    } catch (e) { toast("解析异常"); }
  };

  $("btnToggleBandEdit").onclick = () => {
    $("bandSliders").hidden = !$("bandSliders").hidden;
    $("btnToggleBandEdit").textContent = $("bandSliders").hidden ? "调整列框" : "收起";
  };

  $("btnCloudRerun").onclick = () => {
    if (typeof api.reprocessLastWithBaiduCloud === "function") {
      api.reprocessLastWithBaiduCloud();
    }
  };

  ["sAssetMin", "sAssetMax", "sAccMin", "sAccMax", "sAddrMin", "sAddrMax"].forEach((id) => {
    $(id).oninput = () => {
      const aMin = Number($("sAssetMin").value) / 100;
      const aMax = Math.max(aMin + 0.08, Number($("sAssetMax").value) / 100);
      const uMinRaw = Number($("sAccMin").value);
      const uMin = uMinRaw < 0 ? -1 : uMinRaw / 100;
      const uMax = uMin < 0 ? -1 : Math.max(uMin + 0.06, Number($("sAccMax").value) / 100);
      const dMinRaw = Number($("sAddrMin").value);
      const dMin = dMinRaw < 0 ? -1 : dMinRaw / 100;
      const dMax = dMin < 0 ? -1 : Math.max(dMin + 0.08, Number($("sAddrMax").value) / 100);
      state.stage.bands = { assetMinX: aMin, assetMaxX: aMax, accountMinX: uMin, accountMaxX: uMax, addressMinX: dMin, addressMaxX: dMax };
      api.setOcrBands(aMin, aMax, uMin, uMax, dMin, dMax);
      updateBandOverlayVisuals();
    };
  });

  function updateBandOverlayVisuals() {
    const b = state.stage.bands;
    const setBand = (id, min, max) => {
      const el = $(id);
      if (min < 0 || max <= min) { el.hidden = true; return; }
      el.hidden = false;
      el.style.left = (min * 100) + "%";
      el.style.width = ((max - min) * 100) + "%";
    };
    setBand("bandAsset", b.assetMinX, b.assetMaxX);
    setBand("bandAcc", b.accountMinX, b.accountMaxX);
    setBand("bandAddr", b.addressMinX, b.addressMaxX);
  }

  $("btnClearStage").onclick = () => {
    api.resetOcrStage();
    resetStageState();
    renderImportStage();
  };

  $("passedToggleHead").onclick = () => {
    state.passedExpanded = !state.passedExpanded;
    $("passedList").hidden = !state.passedExpanded;
    $("passedToggleText").textContent = state.passedExpanded ? "收起" : "展开";
  };

  window.onOcrProgress = (p) => {
    $("ocrBusyBar").hidden = !p.busy;
    if (p.msg) $("ocrBusyMsg").textContent = p.msg;
  };
  window.onOcrError = (msg) => {
    $("ocrBusyBar").hidden = true;
    toast(msg || "识别失败");
  };
  window.onOcrResult = (res) => {
    $("ocrBusyBar").hidden = true;
    applyOcrResult(res);
    if (res.autoOpenImport && state.districtId) navigate("import");
    else if (res.autoOpenImport && !state.districtId) {
      toast("已识别 " + (res.total || 0) + " 条，请先新建或选择一个台区再导入");
    }
  };
  window.onNativeError = (msg) => toast(msg || "操作失败");
  window.onEvidencePhotoSaved = (res) => {
    toast("已保存带水印现场照片");
    if (state.view === "workspace") renderWorkspace();
    if (!$("modalBackdrop").hidden && state.lastActiveModalMeter) {
      const m = state.lastActiveModalMeter;
      closeModal();
      openMeterModal(m.kind, m.id);
    }
  };
  window.onExportDone = (res) => toast(`已生成报告：${res.fileName} (${fmtBytes(res.sizeBytes)})`);
  window.onCloudTestResult = (res) => {
    const el = $("cloudTestStatus");
    if (!el) return;
    el.textContent = (res.ok ? "✓ " : "✕ ") + (res.msg || "");
    el.style.color = res.ok ? "#166534" : "#DC2626";
    toast(res.msg || (res.ok ? "连接成功" : "连接失败"));
    renderSettingsBadgeOnly();
  };

  window.onTableInspectReady = (info) => {
    const sheets = Array.isArray(info.sheets) ? info.sheets : [];
    const rows = Array.isArray(info.previewRows) ? info.previewRows : [];
    const maxCols = Math.max(1, info.maxCols || 1);
    const det = info.detectedMapping || {};
    const headerRow = det.headerRow >= 0 ? det.headerRow : 0;
    const headerCells = rows[headerRow] || [];

    const colOptions = (selected, allowNone) => {
      let html = allowNone ? `<option value="-1" ${selected < 0 ? "selected" : ""}>（不导入）</option>` : "";
      for (let i = 0; i < maxCols; i++) {
        const lbl = (headerCells[i] || `列${i + 1}`).toString().slice(0, 14);
        html += `<option value="${i}" ${selected === i ? "selected" : ""}>列${i + 1}: ${esc(lbl)}</option>`;
      }
      return html;
    };

    const sheetBar = sheets.length > 1
      ? `<label class="field-label">选择工作表（Sheet，共 ${sheets.length} 个）</label>
         <select id="mpSheetSel" class="field-input">${sheets.map((s) => `<option value="${s.index}" ${s.index === info.sheetIndex ? "selected" : ""}>${esc(s.name)}</option>`).join("")}</select>`
      : "";

    const tblHtml = `<div class="map-table-wrap"><table class="map-table">${rows.map((r, ri) =>
      `<tr>${Array.from({ length: maxCols }, (_, ci) => {
        const tag = ri === headerRow ? "th" : "td";
        return `<${tag}>${esc(r[ci] || "")}</${tag}>`;
      }).join("")}</tr>`
    ).join("")}</table></div>`;

    const rowOpts = rows.map((_, ri) => `<option value="${ri}" ${ri === headerRow ? "selected" : ""}>第 ${ri + 1} 行</option>`).join("")
      + `<option value="-1" ${det.headerRow < 0 ? "selected" : ""}>无表头</option>`;

    openModal(`确认表格列映射（共 ${info.rowCount || 0} 行）`, `
      ${sheetBar}
      ${tblHtml}
      <div class="map-grid">
        <label>表头所在行<select id="mpHeaderRow">${rowOpts}</select></label>
        <label>资产号（必选）<select id="mpAsset">${colOptions(det.assetCol, false)}</select></label>
        <label>户号<select id="mpAcc">${colOptions(det.accountCol, true)}</select></label>
        <label>户名/俗称<select id="mpName">${colOptions(det.nameCol, true)}</select></label>
        <label>地址<select id="mpAddr">${colOptions(det.addressCol, true)}</select></label>
        <label>台区名称（可自动拆）<select id="mpDist">${colOptions(det.districtCol, true)}</select></label>
        <label>表箱号<select id="mpBox">${colOptions(det.boxCol, true)}</select></label>
        <label>单/三相（表计类型/型号）<select id="mpPhase">${colOptions(det.phaseCol, true)}</select></label>
        <label>光伏标识（类别/备注）<select id="mpPv">${colOptions(det.pvCol, true)}</select></label>
      </div>
    `, [
      { label: "取消", cls: "ghost", onClick: closeModal },
      { label: "按此映射解析", cls: "primary", onClick: () => {
        const a = Number($("mpAsset").value);
        if (a < 0) { toast("请指定资产号列"); return; }
        api.applyTableMapping(Number($("mpHeaderRow").value), a,
          Number($("mpAcc").value), Number($("mpName").value),
          Number($("mpAddr").value), Number($("mpDist").value), Number($("mpBox").value),
          Number($("mpPhase").value), Number($("mpPv").value));
        closeModal();
      }}
    ]);

    if ($("mpSheetSel")) {
      $("mpSheetSel").onchange = () => {
        api.loadTableSheetPreview(Number($("mpSheetSel").value));
      };
    }
  };

  function applyOcrResult(res) {
    state.stage.pagesScanned = res.pagesScanned || state.stage.pagesScanned;
    state.stage.added = res.added || 0;
    state.stage.deduped = res.deduped || 0;
    state.stage.conflicts = res.conflicts || 0;
    state.stage.dominantPrefix = res.dominantPrefix || "";
    state.stage.qualityHint = res.qualityHint || "";
    state.stage.cloudSummary = res.cloudSummary || "";
    if (res.scientificCount != null) state.stage.scientificCount = res.scientificCount;
    if (Array.isArray(res.scientificSamples)) state.stage.scientificSamples = res.scientificSamples;
    if (res.districtCounts) state.stage.districtCounts = res.districtCounts;
    if (res.previewPath) state.stage.previewPath = res.previewPath;
    if (res.bands) {
      state.stage.bands = res.bands;
      $("sAssetMin").value = Math.round(res.bands.assetMinX * 100);
      $("sAssetMax").value = Math.round(res.bands.assetMaxX * 100);
      $("sAccMin").value = res.bands.accountMinX < 0 ? -5 : Math.round(res.bands.accountMinX * 100);
      $("sAccMax").value = res.bands.accountMaxX < 0 ? 35 : Math.round(res.bands.accountMaxX * 100);
      $("sAddrMin").value = res.bands.addressMinX < 0 ? -5 : Math.round(res.bands.addressMinX * 100);
      $("sAddrMax").value = res.bands.addressMaxX < 0 ? 98 : Math.round(res.bands.addressMaxX * 100);
    }
    state.stage.rows = (res.rows || []).map((r) => ({ ...r, originalOcrNo: r.assetNo }));
    renderImportStage();
  }

  function renderImportStage() {
    const s = state.stage;
    if (s.previewPath) {
      $("ocrPreviewCard").hidden = false;
      $("ocrPreviewImg").src = tmpUrl(s.previewPath);
      updateBandOverlayVisuals();
    } else {
      $("ocrPreviewCard").hidden = true;
    }

    if (s.qualityHint) {
      $("ocrQualityWarn").hidden = false;
      $("ocrQualityWarn").textContent = "⚠ " + s.qualityHint;
    } else {
      $("ocrQualityWarn").hidden = true;
    }

    if (s.cloudSummary) {
      $("ocrCloudSummary").hidden = false;
      $("ocrCloudSummary").textContent = "☁ " + s.cloudSummary;
    } else {
      $("ocrCloudSummary").hidden = true;
    }

    if (s.scientificCount > 0) {
      $("ocrSciWarn").hidden = false;
      const sample = (s.scientificSamples || []).slice(0, 3).join("、");
      $("ocrSciWarn").textContent = `⚠ 检测到 ${s.scientificCount} 处疑似 Excel 科学计数法截断（例：${sample}）。22 位数字可能已永久丢失末位，建议在电脑上重新导出 .xlsx 或把该列设为文本格式！`;
    } else {
      $("ocrSciWarn").hidden = true;
    }

    const distEntries = Object.entries(s.districtCounts || {}).filter(([k]) => k && k.trim());
    if (distEntries.length >= 2) {
      $("ocrSplitCard").hidden = false;
      $("ocrSplitLabel").textContent = `按「台区名称」自动拆分为 ${distEntries.length} 个台区任务`;
      $("ocrSplitChips").innerHTML = distEntries.slice(0, 8).map(([k, v]) => `<span class="badge">${esc(k)} (${v})</span>`).join("");
    } else {
      $("ocrSplitCard").hidden = true;
    }

    const total = s.rows.length;
    $("importCommitBar").hidden = state.view !== "import" || total === 0;
    $("btnCommitImport").textContent = `确认导入至【${state.districtName || "当前台区"}】（${total} 条）`;

    if (total === 0) {
      $("ocrStageSummary").hidden = true;
      $("reviewSection").hidden = true;
      return;
    }

    const needReview = s.rows.filter((r) => r.needsReview);
    const passed = s.rows.filter((r) => !r.needsReview);

    $("ocrStageSummary").hidden = false;
    let sumText = `共 ${total} 条`;
    if (s.pagesScanned > 0) sumText = `已扫 ${s.pagesScanned} 页 · ` + sumText;
    if (s.deduped > 0) sumText += ` · 自动去重 ${s.deduped}`;
    if (s.dominantPrefix) sumText += ` · 主流前缀 ${s.dominantPrefix}`;
    $("ocrSumText").textContent = sumText;

    $("reviewSection").hidden = false;
    $("reviewTitle").textContent = `待复核异常项（${needReview.length}）`;
    const rBox = $("reviewList");
    rBox.innerHTML = "";
    if (needReview.length === 0) {
      rBox.innerHTML = `<div class="card review-card ok muted small center-text">全部条目均通过 22 位长度与置信度校验，可直接确认导入！</div>`;
    } else {
      needReview.forEach((r) => rBox.appendChild(buildReviewCard(r)));
    }

    $("passedToggleHead").hidden = passed.length === 0;
    $("passedTitle").textContent = `已通过校验项（${passed.length}）`;
    const pBox = $("passedList");
    pBox.innerHTML = "";
    passed.forEach((r) => pBox.appendChild(buildReviewCard(r)));
    pBox.hidden = !state.passedExpanded;
    $("passedToggleText").textContent = state.passedExpanded ? "收起" : "展开";
  }

  function cloudChip(r) {
    if (r.cloudStatus === "AGREED") return `<span class="badge blue">☁ 百度一致</span>`;
    if (r.cloudStatus === "SUGGESTED") return `<span class="badge blue">☁ 百度已补齐</span>`;
    if (r.cloudStatus === "CONFLICT") return `<span class="badge red">☁ 与本地冲突</span>`;
    if (r.cloudStatus === "CLOUD_FULL") return `<span class="badge blue">☁ 百度识别</span>`;
    if (r.cloudStatus === "TABLE_V2") return `<span class="badge blue">▦ 表格V2</span>`;
    return "";
  }

  function phasePvChips(m) {
    let h = "";
    if (m.meterPhase === "SINGLE") h += `<span class="badge phase-s">单相</span>`;
    else if (m.meterPhase === "THREE") h += `<span class="badge phase-t">三相</span>`;
    if (m.isPv) h += `<span class="badge pv">☀ 光伏</span>`;
    return h;
  }

  function buildReviewCard(r) {
    const card = document.createElement("div");
    card.className = "card review-card " + (!r.validLength ? "bad" : (r.needsReview ? "" : "ok"));
    const cropHtml = r.cropPath ? `<div class="crop-box"><img src="${cropUrl(r.cropPath)}" alt="原图切片" data-zoom="${cropUrl(r.cropPath)}" /></div>` : "";
    card.innerHTML = `
      ${cropHtml}
      <div class="row-between">
        <div class="asset-mono">${renderHighlightedAsset(r.assetNo, r.lowConfIndices, "char-low")}</div>
        <div style="display:flex;gap:4px;flex-shrink:0;flex-wrap:wrap;justify-content:flex-end;">
          ${phasePvChips(r)}
          ${cloudChip(r)}
          <span class="badge ${r.validLength ? "green" : "red"}">${r.assetNo.length}位</span>
        </div>
      </div>
      <div class="meta-line">${[
        r.customerName ? "户名：" + esc(r.customerName) : "",
        "户号：" + esc(r.accountNo || "—"),
        r.address ? "地址：" + esc(r.address) : "",
        r.boxAssetNo ? "表箱：" + esc(r.boxAssetNo) : ""
      ].filter(Boolean).join(" · ")}</div>
      ${r.warning ? `<div class="warn-note">⚠ ${esc(r.warning)}</div>` : ""}
    `;
    card.onclick = (e) => {
      const z = e.target.closest("[data-zoom]");
      if (z) { e.stopPropagation(); showLightbox(z.dataset.zoom); return; }
      openEditStageRowModal(r);
    };
    return card;
  }

  function openEditStageRowModal(r) {
    const cropHtml = r.cropPath ? `<div class="crop-box"><img src="${cropUrl(r.cropPath)}" alt="原图切片" /></div>` : "";
    const cloudBtnHtml = r.cloudSuggestedNo
      ? `<button type="button" class="btn outline sm block mt8" id="mUseCloudBtn">采用百度建议值：${esc(formatAsset(r.cloudSuggestedNo))}</button>`
      : "";
    openModal("校对识别结果", `
      ${cropHtml}
      ${cloudBtnHtml}
      <label class="field-label">电表资产号（22 位纯数字） <span id="editLenHint" class="badge"></span></label>
      <input id="mRowAsset" class="field-input mono" inputmode="numeric" value="${esc(r.assetNo)}" />
      <label class="field-label">户号</label>
      <input id="mRowAcc" class="field-input" value="${esc(r.accountNo)}" />
      <label class="field-label">户名 / 俗称</label>
      <input id="mRowName" class="field-input" value="${esc(r.customerName || "")}" />
      <label class="field-label">地址</label>
      <input id="mRowAddr" class="field-input" value="${esc(r.address)}" />
    `, [
      { label: "删除该行", cls: "danger", onClick: () => {
        state.stage.rows = state.stage.rows.filter((x) => x !== r);
        closeModal(); renderImportStage();
      }},
      { label: "保存并标为已核", cls: "primary", onClick: () => {
        const val = ($("mRowAsset").value || "").replace(/\s+/g, "");
        r.assetNo = val;
        r.accountNo = ($("mRowAcc").value || "").trim();
        r.customerName = ($("mRowName").value || "").trim();
        r.address = ($("mRowAddr").value || "").trim();
        r.validLength = /^\d{22}$/.test(val);
        r.needsReview = !r.validLength;
        r.lowConfIndices = "";
        r.warning = r.validLength ? "" : `长度 ${val.length} 位（标准 22 位）`;
        closeModal(); renderImportStage();
      }}
    ]);
    const updLen = () => {
      const v = ($("mRowAsset").value || "").replace(/\s+/g, "");
      const h = $("editLenHint");
      h.textContent = `${v.length}/22`;
      h.className = "badge " + (/^\d{22}$/.test(v) ? "green" : "red");
    };
    $("mRowAsset").oninput = updLen;
    if ($("mUseCloudBtn")) {
      $("mUseCloudBtn").onclick = () => {
        $("mRowAsset").value = r.cloudSuggestedNo;
        updLen();
      };
    }
    updLen();
  }

  $("btnCommitImport").onclick = () => {
    if (state.stage.rows.length === 0) return;
    const distEntries = Object.entries(state.stage.districtCounts || {}).filter(([k]) => k && k.trim());
    const shouldSplit = distEntries.length >= 2 && $("chkSplitDistricts").checked;
    const rowsJson = JSON.stringify(state.stage.rows);

    if (shouldSplit) {
      openConfirm("按台区自动拆分导入",
        `将自动创建/更新 ${distEntries.length} 个台区（共 ${state.stage.rows.length} 条），并保留已有台区的实扫、免扫与照片记录。`,
        "确认拆分导入", () => {
          const res = JSON.parse(api.commitSplitImport(rowsJson, state.districtName || "") || "{}");
          if (res.error) { toast("导入失败：" + res.error); return; }
          toast(`已拆入 ${res.districtCount || 0} 个台区：新增 ${res.inserted || 0}，更新 ${res.updated || 0}`);
          resetStageState();
          navigate("home");
        }, false);
      return;
    }

    if (!state.districtId) { toast("请先选择或创建台区"); return; }
    const doCommit = () => {
      const res = JSON.parse(api.commitImportRows(state.districtId, rowsJson) || "{}");
      if (res.error) { toast("导入失败：" + res.error); return; }
      toast(`导入完成：新增 ${res.inserted || 0}，更新 ${res.updated || 0}`);
      resetStageState();
      state.filter = "all";
      navigate("workspace");
    };
    const prev = JSON.parse(api.previewIncrementalImport(state.districtId, rowsJson) || "{}");
    if (prev.existingTotal > 0) {
      openConfirm("增量导入对比预览",
        `本台区已有 ${prev.existingTotal} 块表。本次导入：新增 ${prev.added || 0} 块，更新资料 ${prev.updatedKeepProgress || 0} 块（保留已实扫/免扫进度 ${prev.preservedDone || 0} 块），新版未出现 ${prev.notInNew || 0} 块（不会被删除）。`,
        "确认增量导入", doCommit, false);
    } else {
      doCommit();
    }
  };

  // ===================== SCREEN 3: WORKSPACE =====================

  document.querySelectorAll("#wsFilterPills .pill").forEach((b) => {
    b.onclick = () => {
      document.querySelectorAll("#wsFilterPills .pill").forEach((p) => p.classList.remove("active"));
      b.classList.add("active");
      state.filter = b.dataset.filter;
      renderWorkspaceList();
    };
  });

  $("wsSearchInput").oninput = () => {
    state.wsQuery = $("wsSearchInput").value.trim();
    $("wsSearchClear").hidden = !state.wsQuery;
    renderWorkspaceList();
  };
  $("wsSearchClear").onclick = () => {
    $("wsSearchInput").value = "";
    $("wsSearchInput").oninput();
  };

  $("btnWsImport").onclick = () => {
    api.resetOcrStage();
    resetStageState();
    navigate("import");
  };
  $("btnWsScan").onclick = () => {
    const st = JSON.parse(api.getDistrictStats(state.districtId) || "{}");
    if (!st.total) { toast("请先导入本台区电表资产号"); navigate("import"); return; }
    api.startScanner(state.districtId, state.districtName);
  };

  function updateBatchSkipBar() {
    $("wsActionBar").hidden = state.view !== "workspace" || state.batchSkipMode;
    $("batchSkipBar").hidden = state.view !== "workspace" || !state.batchSkipMode;
    $("btnToggleBatchSkip").classList.toggle("active", state.batchSkipMode);
    $("btnConfirmBatchSkip").textContent = `标为偏远免扫（${state.batchSelectedIds.size} 块）`;
  }

  $("btnToggleBatchSkip").onclick = () => {
    state.batchSkipMode = !state.batchSkipMode;
    state.boxGroupMode = false;
    state.batchSelectedIds.clear();
    $("btnToggleBoxView").classList.remove("active");
    updateBatchSkipBar();
    renderWorkspaceList();
  };
  $("btnCancelBatchSkip").onclick = () => {
    state.batchSkipMode = false;
    state.batchSelectedIds.clear();
    updateBatchSkipBar();
    renderWorkspaceList();
  };
  $("btnConfirmBatchSkip").onclick = () => {
    if (state.batchSelectedIds.size === 0) { toast("请先勾选要免扫的电表"); return; }
    let chosen = SKIP_REASONS[0];
    openModal(`批量标为偏远免扫（${state.batchSelectedIds.size} 块）`, `
      <label class="field-label">免扫原因（点击选择）</label>
      <div class="chip-wrap" id="bsReasonChips">${SKIP_REASONS.map((r, i) => `<button type="button" class="tag-chip ${i === 0 ? "active" : ""}" data-r="${esc(r)}">${esc(r)}</button>`).join("")}</div>
      <label class="field-label">补充备注（可选）</label>
      <input id="bsRemark" class="field-input" placeholder="例：后山果园/鱼塘表，下次顺路补扫" />
      <div class="muted xs mt8">提示：免扫电表独立统计，不计入「已实扫」完成率；日后若顺路扫到会自动转正为已实扫。</div>
    `, [
      { label: "取消", cls: "ghost", onClick: closeModal },
      { label: "确认标记免扫", cls: "primary", onClick: () => {
        const ids = Array.from(state.batchSelectedIds);
        api.batchSkipMeters(state.districtId, JSON.stringify(ids), chosen, $("bsRemark").value || "");
        state.batchSkipMode = false;
        state.batchSelectedIds.clear();
        closeModal();
        updateBatchSkipBar();
        toast(`已标为偏远免扫：${ids.length} 块`, {
          duration: 4200,
          action: {
            label: "撤销",
            onClick: () => {
              try {
                const n = api.batchUnskipMeters(state.districtId, JSON.stringify(ids));
                toast(`已撤销 ${n} 块免扫标记`);
              } catch (e) {}
              renderWorkspace();
            }
          }
        });
        renderWorkspace();
      }}
    ]);
    document.querySelectorAll("#bsReasonChips .tag-chip").forEach((c) => {
      c.onclick = () => {
        document.querySelectorAll("#bsReasonChips .tag-chip").forEach((x) => x.classList.remove("active"));
        c.classList.add("active");
        chosen = c.dataset.r;
      };
    });
  };

  $("btnToggleBoxView").onclick = () => {
    state.boxGroupMode = !state.boxGroupMode;
    state.batchSkipMode = false;
    state.batchSelectedIds.clear();
    $("btnToggleBoxView").classList.toggle("active", state.boxGroupMode);
    updateBatchSkipBar();
    renderWorkspaceList();
  };

  function renderWorkspace() {
    if (!state.districtId) return;
    const st = JSON.parse(api.getDistrictStats(state.districtId) || "{}");
    $("wsKpiStrip").innerHTML = `
      <div class="kpi-box"><div class="kpi-num">${st.total || 0}</div><div class="kpi-lbl">台账总表</div></div>
      <div class="kpi-box"><div class="kpi-num green">${st.matched || 0}</div><div class="kpi-lbl">已实扫</div></div>
      <div class="kpi-box"><div class="kpi-num indigo">${st.skipped || 0}</div><div class="kpi-lbl">偏远免扫</div></div>
      <div class="kpi-box"><div class="kpi-num amber">${st.unverified || 0}</div><div class="kpi-lbl">未核对</div></div>
    `;
    $("cnt-all").textContent = st.total || 0;
    $("cnt-unv").textContent = st.unverified || 0;
    $("cnt-mat").textContent = st.matched || 0;
    $("cnt-skip").textContent = st.skipped || 0;
    $("cnt-sus").textContent = st.suspect || 0;
    $("cnt-ext").textContent = st.extraTotal || 0;
    $("btnToggleBoxView").hidden = !(st.boxCount > 0);
    $("btnToggleBoxView").textContent = `▦ 按表箱分组 (${st.boxCount || 0})`;

    const hasTypes = (st.singleTotal || 0) > 0 || (st.threeTotal || 0) > 0 || (st.pvTotal || 0) > 0;
    $("wsTypeFilterRow").hidden = !hasTypes;
    $("tcnt-s").textContent = st.singleTotal || 0;
    $("tcnt-t").textContent = st.threeTotal || 0;
    $("tcnt-p").textContent = st.pvTotal || 0;
    document.querySelectorAll("#wsTypeFilterRow .tool-chip").forEach((b) => {
      b.classList.toggle("active", b.dataset.type === state.typeFilter);
      b.onclick = () => {
        state.typeFilter = b.dataset.type;
        state.boxGroupMode = false;
        $("btnToggleBoxView").classList.remove("active");
        renderWorkspace();
      };
    });

    const unvBar = $("wsUnvTypeBar");
    if ((st.unvSingle || 0) > 0 || (st.unvThree || 0) > 0 || (st.unvPv || 0) > 0) {
      unvBar.hidden = false;
      const parts = [];
      if (st.unvSingle > 0) parts.push(`<button type="button" class="jump-chip" data-jump="single">单相 ${st.unvSingle}</button>`);
      if (st.unvThree > 0) parts.push(`<button type="button" class="jump-chip" data-jump="three">三相 ${st.unvThree}</button>`);
      if (st.unvPv > 0) parts.push(`<button type="button" class="jump-chip pv" data-jump="pv">☀ 光伏 ${st.unvPv}</button>`);
      unvBar.innerHTML = `<span>⚠ 还有未扫：</span>${parts.join("")}`;
      unvBar.querySelectorAll("[data-jump]").forEach((btn) => {
        btn.onclick = () => {
          state.filter = "unverified";
          state.typeFilter = btn.dataset.jump;
          state.boxGroupMode = false;
          $("btnToggleBoxView").classList.remove("active");
          renderWorkspace();
        };
      });
    } else {
      unvBar.hidden = true;
    }

    updateBatchSkipBar();

    document.querySelectorAll("#wsFilterPills .pill").forEach((p) => {
      p.classList.toggle("active", p.dataset.filter === state.filter);
    });
    renderWorkspaceList();
  }

  function renderWorkspaceList() {
    const box = $("wsList");
    box.innerHTML = "";
    const q = state.wsQuery;

    if (state.boxGroupMode) {
      const groups = JSON.parse(api.queryBoxGroups(state.districtId) || "[]");
      $("wsEmpty").hidden = groups.length > 0;
      groups.forEach((g) => {
        const pct = g.total > 0 ? Math.round((g.matched * 100) / g.total) : 0;
        const skipPct = g.total > 0 ? Math.round((g.skipped * 100) / g.total) : 0;
        const card = document.createElement("div");
        card.className = "card box-group-card " + (g.unverified === 0 ? "all-done" : "has-unv");
        card.innerHTML = `
          <div class="row-between">
            <strong class="asset-mono" style="font-size:14.5px;">${esc(g.boxNo)}</strong>
            <span class="badge ${g.unverified === 0 ? "green" : "amber"}">${g.unverified === 0 ? "已闭环" : "未扫 " + g.unverified}</span>
          </div>
          <div class="progress-track">
            <div class="progress-fill" style="width:${pct}%"></div>
            <div class="progress-fill skip" style="width:${Math.min(100 - pct, skipPct)}%"></div>
          </div>
          <div class="badge-row">
            <span class="badge">共 ${g.total}</span>
            <span class="badge green">已实扫 ${g.matched}</span>
            ${g.skipped > 0 ? `<span class="badge indigo">免扫 ${g.skipped}</span>` : ""}
            ${g.addressSample ? `<span class="muted xs">${esc(g.addressSample)}</span>` : ""}
          </div>
        `;
        card.onclick = () => {
          if (g.isEmptyBox) { toast("这些电表未填写表箱号"); return; }
          state.boxGroupMode = false;
          $("btnToggleBoxView").classList.remove("active");
          state.filter = "all";
          state.wsQuery = g.boxNo;
          $("wsSearchInput").value = g.boxNo;
          $("wsSearchClear").hidden = false;
          renderWorkspace();
        };
        box.appendChild(card);
      });
      return;
    }

    let items = [];
    if (state.filter === "suspect" || state.filter === "extra") {
      items = JSON.parse(api.queryUnmatchedScans(state.districtId, state.filter, q) || "[]");
      $("wsEmpty").hidden = items.length > 0;
      $("wsEmptyTitle").textContent = state.filter === "suspect" ? "无疑似待确认记录" : "无多出或串台区电表";
      $("wsEmptyDesc").textContent = "现场扫码时若发现 OCR 误差或不属于本台区的电表，会自动汇总到这里。";
      items.forEach((s) => box.appendChild(buildScanCard(s)));
      return;
    }

    items = JSON.parse((typeof api.queryMetersFiltered === "function"
      ? api.queryMetersFiltered(state.districtId, state.filter, state.typeFilter, q)
      : api.queryMeters(state.districtId, state.filter, q)) || "[]");
    $("wsEmpty").hidden = items.length > 0;
    $("wsEmptyTitle").textContent = q ? `未找到“${q}”` : (state.filter === "skipped" ? "暂无偏远免扫电表" : (state.filter === "matched" ? "尚未扫到任何电表" : "当前筛选下没有记录"));
    $("wsEmptyDesc").textContent = q ? "可尝试输入后 4 位、户名俗称、户号或表箱号。" : "点击右下角“开始连扫核对”或先导入台账。";
    items.forEach((m) => box.appendChild(buildMeterCard(m)));
  }

  function buildMeterCard(m) {
    const card = document.createElement("div");
    const stCls = m.status === "MATCHED" ? "matched" : (m.status === "SKIPPED" ? "skipped" : (m.status === "MISSING" ? "missing" : ""));
    const selected = state.batchSkipMode && state.batchSelectedIds.has(m.id);
    card.className = "card meter-card " + stCls + (selected ? " selected-batch" : "");
    const badgeHtml = m.status === "MATCHED"
      ? `<span class="badge green">✓ 已实扫${m.verifyMethod === "MANUAL" ? "·手录" : (m.verifyMethod === "FUZZY_CONFIRMED" ? "·已修正" : "")}</span>`
      : (m.status === "SKIPPED" ? `<span class="badge indigo">↷ 免扫${m.skipReason ? "·" + esc(m.skipReason) : ""}</span>`
        : (m.status === "MISSING" ? `<span class="badge amber">找不到/缺表</span>` : `<span class="badge">未扫</span>`));
    const tags = Array.isArray(m.tags) ? m.tags : [];
    const photos = Array.isArray(m.evidencePhotos) ? m.evidencePhotos : [];
    const checkHtml = state.batchSkipMode && m.status !== "MATCHED"
      ? `<input type="checkbox" class="batch-check" ${selected ? "checked" : ""} />` : "";
    card.innerHTML = `
      <div class="row-between" style="align-items:flex-start;">
        <div style="display:flex;align-items:center;min-width:0;flex:1;">
          ${checkHtml}
          <div style="min-width:0;">
            ${m.customerName ? `<div class="mc-cust-name">${esc(m.customerName)}</div>` : ""}
            <div class="asset-mono" style="font-size:15.5px;">${esc(formatAsset(m.assetNo))}</div>
          </div>
        </div>
        ${badgeHtml}
      </div>
      <div class="meta-line">${[
        m.accountNo ? "户号 " + esc(m.accountNo) : "",
        m.address ? esc(m.address) : "",
        m.boxAssetNo ? "表箱 " + esc(m.boxAssetNo) : ""
      ].filter(Boolean).join(" · ") || "无附加户号地址"}</div>
      <div class="row-between mt8" style="gap:6px;flex-wrap:wrap;">
        <div class="badge-row" style="margin:0;">
          ${phasePvChips(m)}
          ${tags.map((t) => `<span class="badge amber">${esc(t)}</span>`).join("")}
          ${photos.length ? `<span class="badge">📷 ${photos.length}</span>` : ""}
          ${m.verifiedAt ? `<span class="muted xs">${fmtTime(m.verifiedAt)}</span>` : ""}
        </div>
        <div style="display:flex;gap:6px;flex-shrink:0;">
          <button type="button" class="mini-act-btn" data-copy="${esc(m.assetNo)}">复制</button>
          <button type="button" class="mini-act-btn primary" data-jump-lookup="${esc(m.assetNo)}" data-jump-acc="${esc(m.accountNo || "")}">速查详情 ›</button>
        </div>
      </div>
      ${m.remark ? `<div class="muted xs mt8">备注：${esc(m.remark)}</div>` : ""}
    `;
    card.querySelectorAll("[data-copy]").forEach((btn) => {
      btn.onclick = (e) => {
        e.stopPropagation();
        copyText(btn.dataset.copy, "已复制资产号");
      };
    });
    card.querySelectorAll("[data-jump-lookup]").forEach((btn) => {
      btn.onclick = (e) => {
        e.stopPropagation();
        if (typeof api.openLookupDetail === "function") api.openLookupDetail(btn.dataset.jumpLookup, btn.dataset.jumpAcc || "");
        else toast("请在电能表速查 App 内使用");
      };
    });
    card.onclick = () => {
      if (state.batchSkipMode) {
        if (m.status === "MATCHED") { toast("已实扫的电表无需标为免扫"); return; }
        if (state.batchSelectedIds.has(m.id)) state.batchSelectedIds.delete(m.id);
        else state.batchSelectedIds.add(m.id);
        updateBatchSkipBar();
        renderWorkspaceList();
        return;
      }
      openMeterModal("meter", m.id);
    };
    return card;
  }

  function computeDiffIndices(a, b) {
    const x = String(a || ""), y = String(b || "");
    const diffs = [];
    if (x.length === y.length) {
      for (let i = 0; i < y.length; i++) if (x[i] !== y[i]) diffs.push(i);
      return diffs.join(",");
    }
    const maxLen = Math.min(x.length, y.length);
    for (let i = 0; i < maxLen; i++) if (x[i] !== y[i]) diffs.push(i);
    for (let i = maxLen; i < y.length; i++) diffs.push(i);
    return diffs.join(",");
  }

  function buildScanCard(s) {
    const card = document.createElement("div");
    if (s.matchType === "SUSPECT") {
      const cand = s.candidate || {};
      const diffIdx = computeDiffIndices(s.scannedAssetNo, cand.assetNo || "");
      card.className = "card meter-card suspect";
      card.innerHTML = `
        <div class="row-between">
          <span class="badge amber">? 疑似 OCR 误差</span>
          <span class="muted xs">${fmtTime(s.scannedAt)}</span>
        </div>
        <div class="meta-line mt8">实扫真值：</div>
        <div class="asset-mono">${esc(formatAsset(s.scannedAssetNo))}</div>
        <div class="meta-line mt8">台账识别值（红底为差异位）：</div>
        <div class="asset-mono">${renderHighlightedAsset(cand.assetNo || "—", diffIdx, "char-diff")}</div>
        ${cand.cropPath ? `<div class="crop-box mt8"><img src="${cropUrl(cand.cropPath)}" alt="原图切片" /></div>` : ""}
        <div class="btn-row mt8">
          <button class="btn primary sm flex1" data-act="confirm">是同一块，修正并核对</button>
          <button class="btn danger sm" data-act="reject">记为盘外</button>
        </div>
      `;
      card.onclick = (e) => {
        const act = e.target.closest("[data-act]")?.dataset.act;
        if (act === "confirm") {
          api.confirmFuzzyMatch(state.districtId, s.scannedAssetNo, s.matchedMeterId);
          toast("已修正台账并标记已核对");
          renderWorkspace();
        } else if (act === "reject") {
          api.rejectFuzzyMatch(state.districtId, s.scannedAssetNo);
          toast("已按盘外/串台区归类");
          renderWorkspace();
        }
      };
      return card;
    }

    const isCross = s.matchType === "OTHER_DISTRICT";
    card.className = "card meter-card " + (isCross ? "cross" : "extra");
    const tags = Array.isArray(s.tags) ? s.tags : [];
    const photos = Array.isArray(s.evidencePhotos) ? s.evidencePhotos : [];
    card.innerHTML = `
      <div class="row-between">
        <span class="badge ${isCross ? "orange" : "red"}">${isCross ? "⚠ 串台区 → " + esc(s.sourceDistrictName) : "✕ 多出 / 盘盈"}</span>
        <span class="muted xs">${fmtTime(s.scannedAt)}</span>
      </div>
      <div class="asset-mono mt8">${esc(formatAsset(s.scannedAssetNo))}</div>
      ${isCross ? `<div class="meta-line">归属户号：${esc(s.sourceAccountNo || "—")} · ${esc(s.sourceAddress || "无地址")}</div>` : ""}
      ${(tags.length || photos.length || s.remark) ? `
        <div class="badge-row mt8">
          ${tags.map((t) => `<span class="badge orange">${esc(t)}</span>`).join("")}
          ${photos.length ? `<span class="badge">📷 ${photos.length}</span>` : ""}
        </div>
        ${s.remark ? `<div class="muted xs mt8">备注：${esc(s.remark)}</div>` : ""}
      ` : ""}
    `;
    card.onclick = () => openMeterModal("scan", s.id, s);
    return card;
  }

  function openMeterModal(kind, id, scanObj) {
    loadTags();
    state.lastActiveModalMeter = { kind, id };
    if (kind === "meter") {
      const list = JSON.parse(api.queryMeters(state.districtId, "all", "") || "[]");
      const m = list.find((x) => x.id === id);
      if (!m) return;
      const curTags = new Set(Array.isArray(m.tags) ? m.tags : []);
      const photos = Array.isArray(m.evidencePhotos) ? m.evidencePhotos : [];
      const diffNote = (m.originalOcrNo && m.originalOcrNo !== m.assetNo)
        ? `<div class="warn-note">原 OCR 识别值：${esc(m.originalOcrNo)}（已修正留痕）</div>` : "";
      openModal("电表详情与标记", `
        ${m.cropPath ? `<div class="crop-box"><img src="${cropUrl(m.cropPath)}" alt="原图切片" data-zoom="${cropUrl(m.cropPath)}" /></div>` : ""}
        ${diffNote}
        <label class="field-label">核对状态</label>
        <select id="mdStatus" class="field-input">
          <option value="PENDING" ${m.status === "PENDING" ? "selected" : ""}>未扫到（待核对）</option>
          <option value="MATCHED" ${m.status === "MATCHED" ? "selected" : ""}>已实扫核对（匹配）</option>
          <option value="SKIPPED" ${m.status === "SKIPPED" ? "selected" : ""}>偏远免扫（未赴现场）</option>
          <option value="MISSING" ${m.status === "MISSING" ? "selected" : ""}>找不到 / 空表位 / 缺表</option>
        </select>
        <div id="mdSkipReasonWrap" ${m.status === "SKIPPED" ? "" : "hidden"}>
          <label class="field-label">免扫原因</label>
          <div class="chip-wrap" id="mdSkipChips">${SKIP_REASONS.map((r) => `<button type="button" class="tag-chip ${(m.skipReason || SKIP_REASONS[0]) === r ? "active" : ""}" data-r="${esc(r)}">${esc(r)}</button>`).join("")}</div>
        </div>
        <label class="field-label">资产号（22 位）</label>
        <input id="mdAsset" class="field-input mono" inputmode="numeric" value="${esc(m.assetNo)}" />
        <label class="field-label">户名 / 俗称（例：王老五鱼塘）</label>
        <input id="mdName" class="field-input" value="${esc(m.customerName || "")}" placeholder="可选，便于按名字搜免扫表" />
        <label class="field-label">户号</label>
        <input id="mdAcc" class="field-input" value="${esc(m.accountNo)}" />
        <label class="field-label">地址</label>
        <input id="mdAddr" class="field-input" value="${esc(m.address)}" />
        <label class="field-label">表箱号</label>
        <input id="mdBox" class="field-input mono" value="${esc(m.boxAssetNo || "")}" placeholder="可选，填写后可按表箱分组" />
        <label class="field-label">单/三相 与 光伏标识</label>
        <div class="btn-row">
          <select id="mdPhase" class="field-input flex1">
            <option value="" ${!m.meterPhase ? "selected" : ""}>未标注</option>
            <option value="SINGLE" ${m.meterPhase === "SINGLE" ? "selected" : ""}>单相表</option>
            <option value="THREE" ${m.meterPhase === "THREE" ? "selected" : ""}>三相表</option>
          </select>
          <label class="tag-chip ${m.isPv ? "active" : ""}" style="min-height:42px;padding:0 12px;" id="mdPvWrap">
            <input type="checkbox" id="mdIsPv" ${m.isPv ? "checked" : ""} style="accent-color:#EA580C;" /> ☀ 光伏户
          </label>
        </div>
        <label class="field-label">异常快捷标签</label>
        <div class="chip-wrap" id="mdTags">${state.cachedTags.map((t) => `<button type="button" class="tag-chip ${curTags.has(t) ? "active" : ""}" data-tag="${esc(t)}">${esc(t)}</button>`).join("")}</div>
        <label class="field-label">备注</label>
        <input id="mdRemark" class="field-input" value="${esc(m.remark)}" placeholder="补充说明（如：后山果园、换表未入账）" />
        <label class="field-label">现场水印照片（${photos.length}）</label>
        <div class="btn-row">
          <button type="button" class="btn outline sm flex1" id="mdSnapBtn">📷 拍水印现场照</button>
          <button type="button" class="btn outline sm flex1" id="mdOpenLookupBtn">查看速查详情 ›</button>
        </div>
        <div class="photo-grid">${photos.map((p) => `<img src="${photoUrl(p)}" data-zoom="${photoUrl(p)}" />`).join("")}</div>
        ${renderExtraFieldsTable(m.extraJson)}
      `, [
        { label: "取消", cls: "ghost", onClick: closeModal },
        { label: "保存", cls: "primary", onClick: () => {
          const picked = Array.from(document.querySelectorAll("#mdTags .tag-chip.active")).map((b) => b.dataset.tag);
          const srEl = document.querySelector("#mdSkipChips .tag-chip.active");
          const sr = srEl ? srEl.dataset.r : "";
          api.updateMeterDetails(m.id, $("mdAsset").value, $("mdAcc").value, $("mdName").value,
            $("mdAddr").value, $("mdBox").value, $("mdPhase").value, $("mdIsPv").checked,
            $("mdStatus").value, sr, JSON.stringify(picked), $("mdRemark").value);
          closeModal();
          toast("已保存");
          renderWorkspace();
        }}
      ]);
      $("mdStatus").onchange = () => { $("mdSkipReasonWrap").hidden = $("mdStatus").value !== "SKIPPED"; };
      document.querySelectorAll("#mdSkipChips .tag-chip").forEach((c) => {
        c.onclick = () => {
          document.querySelectorAll("#mdSkipChips .tag-chip").forEach((x) => x.classList.remove("active"));
          c.classList.add("active");
        };
      });
      bindModalTagChips();
      $("mdSnapBtn").onclick = () => {
        const picked = Array.from(document.querySelectorAll("#mdTags .tag-chip.active")).map((b) => b.dataset.tag).join("、");
        api.captureEvidencePhoto(state.districtId, m.id, -1, $("mdAsset").value, $("mdAcc").value, picked);
      };
      if ($("mdOpenLookupBtn")) {
        $("mdOpenLookupBtn").onclick = () => {
          if (typeof api.openLookupDetail === "function") api.openLookupDetail($("mdAsset").value, $("mdAcc").value);
        };
      }
      return;
    }

    // Extra / Other District scan record
    const all = JSON.parse(api.queryUnmatchedScans(state.districtId, "extra", "") || "[]");
    const s = scanObj || all.find((x) => x.id === id);
    if (!s) return;
    const curTags = new Set(Array.isArray(s.tags) ? s.tags : []);
    const photos = Array.isArray(s.evidencePhotos) ? s.evidencePhotos : [];
    openModal(s.matchType === "OTHER_DISTRICT" ? "串台区电表留痕" : "多出电表留痕", `
      <div class="asset-mono">${esc(formatAsset(s.scannedAssetNo))}</div>
      ${s.matchType === "OTHER_DISTRICT" ? `<div class="warn-note mt8">归属本机台区：【${esc(s.sourceDistrictName)}】 户号 ${esc(s.sourceAccountNo || "—")} ${esc(s.sourceAddress || "")}</div>` : ""}
      <label class="field-label">异常快捷标签</label>
      <div class="chip-wrap" id="mdTags">${state.cachedTags.map((t) => `<button type="button" class="tag-chip ${curTags.has(t) ? "active" : ""}" data-tag="${esc(t)}">${esc(t)}</button>`).join("")}</div>
      <label class="field-label">备注</label>
      <input id="mdRemark" class="field-input" value="${esc(s.remark)}" placeholder="例：装在2栋1单元表箱最右" />
      <label class="field-label">现场水印照片（${photos.length}）</label>
      <button type="button" class="btn outline sm" id="mdSnapBtn">📷 拍水印现场照</button>
      <div class="photo-grid">${photos.map((p) => `<img src="${photoUrl(p)}" data-zoom="${photoUrl(p)}" />`).join("")}</div>
    `, [
      { label: "删除记录", cls: "danger", onClick: () => {
        api.deleteScanRecord(s.id);
        closeModal(); renderWorkspace(); toast("已删除");
      }},
      { label: "保存", cls: "primary", onClick: () => {
        const picked = Array.from(document.querySelectorAll("#mdTags .tag-chip.active")).map((b) => b.dataset.tag);
        api.updateScanRecordDetails(s.id, JSON.stringify(picked), $("mdRemark").value);
        closeModal(); toast("已保存"); renderWorkspace();
      }}
    ]);
    bindModalTagChips();
    $("mdSnapBtn").onclick = () => {
      const picked = Array.from(document.querySelectorAll("#mdTags .tag-chip.active")).map((b) => b.dataset.tag).join("、");
      api.captureEvidencePhoto(state.districtId, -1, s.id, s.scannedAssetNo, s.sourceAccountNo || "", picked);
    };
  }

  function bindModalTagChips() {
    document.querySelectorAll("#mdTags .tag-chip").forEach((c) => {
      c.onclick = () => c.classList.toggle("active");
    });
    document.querySelectorAll("[data-zoom]").forEach((el) => {
      el.onclick = () => showLightbox(el.dataset.zoom);
    });
  }

  // ===================== SCREEN 4: EXPORT =====================

  function renderExport() {
    const st = JSON.parse(api.getDistrictStats(state.districtId) || "{}");
    $("exportDistName").textContent = state.districtName || "当前台区";
    $("exportKpi").innerHTML = `
      <span class="badge">台账 ${st.total || 0}</span>
      <span class="badge green">已实扫 ${st.matched || 0}</span>
      <span class="badge indigo">免扫 ${st.skipped || 0}</span>
      <span class="badge amber">未扫 ${st.unverified || 0}</span>
      <span class="badge amber">疑似 ${st.suspect || 0}</span>
      <span class="badge red">多出/串台 ${st.extraTotal || 0}</span>
    `;
  }

  document.querySelectorAll("[data-export]").forEach((btn) => {
    btn.onclick = () => {
      const fmt = btn.dataset.export;
      const scope = document.querySelector('input[name="exportScope"]:checked').value;
      toast("正在离线生成报告...");
      api.exportAndShare(state.districtId, fmt, scope === "diff");
    };
  });

  // ===================== SCREEN 5: SETTINGS =====================

  function loadTags() {
    try {
      const cfg = JSON.parse(api.getSettings() || "{}");
      if (Array.isArray(cfg.tags) && cfg.tags.length) state.cachedTags = cfg.tags;
    } catch (e) {}
  }

  function renderSettingsBadgeOnly() {
    try {
      const cfg = JSON.parse(api.getSettings() || "{}");
      const badge = $("cloudStateBadge");
      if (cfg.cloudReady) { badge.textContent = "已启用"; badge.className = "badge green"; }
      else if (cfg.cloudEnabled) { badge.textContent = "待填 Key"; badge.className = "badge amber"; }
      else { badge.textContent = "未启用"; badge.className = "badge"; }
    } catch (e) {}
  }

  function renderSettings() {
    const cfg = JSON.parse(api.getSettings() || "{}");
    $("setTts").checked = !!cfg.tts;
    $("setSound").checked = !!cfg.sound;
    $("setVibrate").checked = !!cfg.vibrate;
    $("setCooldown").value = String(cfg.cooldownMs || 2000);
    $("setFuzzy").value = String(cfg.fuzzyDistance != null ? cfg.fuzzyDistance : 2);
    $("setLowConf").value = Number(cfg.lowConfThreshold || 0.85).toFixed(2);
    $("storageUsageText").textContent = `当前本地占用：${fmtBytes(cfg.storageBytes || 0)}`;
    if ($("photoUsageText")) $("photoUsageText").textContent = `留证照片：${cfg.photoCount || 0} 张（${fmtBytes(cfg.photoBytes || 0)}）`;
    if ($("setAutoPhoto")) $("setAutoPhoto").checked = cfg.autoPhoto !== false;
    if ($("setAutoGps")) $("setAutoGps").checked = cfg.autoGps !== false;
    if ($("setDoubleFrame")) $("setDoubleFrame").checked = cfg.doubleFrame !== false;
    if ($("setShowJumpPill")) $("setShowJumpPill").checked = cfg.showJumpPill !== false;
    if ($("setPrefixEnabled")) $("setPrefixEnabled").checked = !!cfg.prefixEnabled;
    if ($("setGlobalPrefixes")) $("setGlobalPrefixes").value = cfg.globalPrefixes || "";
    renderTtsOrderUI(cfg.ttsFields || "name,phase,pv", cfg.ttsCustomCol || "");

    $("setCloudEnabled").checked = !!cfg.cloudEnabled;
    $("setCloudAuto").checked = cfg.cloudAutoReview !== false;
    $("setBaiduAk").value = cfg.baiduApiKey || "";
    $("setBaiduSk").value = cfg.baiduSecretKey || "";
    renderSettingsBadgeOnly();
    if (window.TSBridge && window.TSBridge.available()) {
      window.TSBridge.call("camera.lenses").then((cam) => {
        if (!cam || !$("storageUsageText")) return;
        const ls = Array.isArray(cam.lenses) && cam.lenses.length
          ? cam.lenses.map((l) => l.label).join(" / ")
          : `${cam.lensCount || 0} 镜`;
        $("storageUsageText").textContent = `本地占用：${fmtBytes(cfg.storageBytes || 0)} · Camera2：${ls}（${cam.minZoom}×–${cam.maxZoom}×）`;
      }).catch(() => {});
    }

    const noNet = !cfg.hasNetworkPermission;
    $("securityStatus").textContent = noNet
      ? "✓ 当前安装包未声明联网权限，仅使用本地能力"
      : "ℹ 核心核对台账保存在本机；联网权限仅在您主动启用百度云 OCR（aip.baidubce.com）等云服务时按需发起，WebView 界面保持本地加载隔离";
    $("securityStatus").className = "sec-status";
    const perms = Array.isArray(cfg.requestedPermissions) ? cfg.requestedPermissions : [];
    $("permList").innerHTML = perms.map((p) => {
      const short = p.replace("android.permission.", "");
      const cls = (short === "INTERNET" || short === "ACCESS_NETWORK_STATE") ? "amber" : "green";
      return `<span class="badge ${cls}">${esc(short)}</span>`;
    }).join("") || `<span class="muted xs">（桌面预览环境）</span>`;

    state.cachedTags = Array.isArray(cfg.tags) ? cfg.tags : state.cachedTags;
    const wrap = $("settingsTagsWrap");
    wrap.innerHTML = "";
    state.cachedTags.forEach((t, idx) => {
      const el = document.createElement("span");
      el.className = "tag-chip active";
      el.innerHTML = `${esc(t)} <span class="del-x">×</span>`;
      el.onclick = () => {
        state.cachedTags.splice(idx, 1);
        api.saveTags(JSON.stringify(state.cachedTags));
        renderSettings();
      };
      wrap.appendChild(el);
    });
  }

  const TTS_ALL_FIELDS = [
    { key: "name", label: "户名" },
    { key: "phase", label: "相别（单相表 / 三相表）" },
    { key: "pv", label: "光伏标识" },
    { key: "tail4", label: "资产号后 4 位" },
    { key: "address", label: "地址" },
    { key: "box", label: "表箱号后 4 位" },
    { key: "custom", label: "自定义导入列" }
  ];
  let curTtsOrder = ["name", "phase", "pv"];

  function copyText(text, okMsg) {
    if (!text) return;
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(() => toast(okMsg || "已复制")).catch(() => fallbackCopy(text, okMsg));
    } else fallbackCopy(text, okMsg);
  }
  function fallbackCopy(text, okMsg) {
    try {
      const ta = document.createElement("textarea");
      ta.value = text; ta.style.position = "fixed"; ta.style.opacity = "0";
      document.body.appendChild(ta); ta.select(); document.execCommand("copy");
      document.body.removeChild(ta); toast(okMsg || "已复制");
    } catch (e) { toast("复制失败"); }
  }

  function renderExtraFieldsTable(rawJson) {
    if (!rawJson || rawJson === "{}") return "";
    let obj = {};
    try { obj = JSON.parse(rawJson); } catch (e) { return ""; }
    const entries = Object.entries(obj).filter(([, v]) => v != null && String(v).trim() !== "");
    if (!entries.length) return "";
    return `
      <label class="field-label">保留的原始列（${entries.length} 列）</label>
      <div class="extra-kv-grid">
        ${entries.map(([k, v]) => `<div class="kv-row"><span class="kv-k">${esc(k)}</span><span class="kv-v">${esc(v)}</span></div>`).join("")}
      </div>
    `;
  }

  function renderTtsOrderUI(fieldsCsv, customCol) {
    const enabled = String(fieldsCsv || "").split(",").map((s) => s.trim()).filter(Boolean);
    curTtsOrder = [...enabled];
    const remaining = TTS_ALL_FIELDS.map((f) => f.key).filter((k) => !curTtsOrder.includes(k));
    const displayKeys = curTtsOrder.concat(remaining);
    const wrap = $("ttsOrderList");
    if (!wrap) return;
    wrap.innerHTML = displayKeys.map((k) => {
      const meta = TTS_ALL_FIELDS.find((x) => x.key === k) || { key: k, label: k };
      const on = enabled.includes(k);
      const pos = curTtsOrder.indexOf(k);
      return `
        <div class="tts-item ${on ? "on" : ""}">
          <label style="display:flex;align-items:center;gap:8px;flex:1;cursor:pointer;">
            <input type="checkbox" data-tts-chk="${k}" ${on ? "checked" : ""} />
            <span>${esc(meta.label)}</span>
          </label>
          ${on ? `<button type="button" class="mini-act-btn" data-tts-up="${k}" ${pos <= 0 ? "disabled" : ""}>↑</button>
                 <button type="button" class="mini-act-btn" data-tts-dn="${k}" ${pos >= curTtsOrder.length - 1 ? "disabled" : ""}>↓</button>` : ""}
        </div>
      `;
    }).join("");
    wrap.querySelectorAll("[data-tts-chk]").forEach((chk) => {
      chk.onchange = () => {
        const k = chk.dataset.ttsChk;
        if (chk.checked) { if (!curTtsOrder.includes(k)) curTtsOrder.push(k); }
        else curTtsOrder = curTtsOrder.filter((x) => x !== k);
        persistFieldScanPrefs();
        renderTtsOrderUI(curTtsOrder.join(","), $("setTtsCustomCol") ? $("setTtsCustomCol").value : "");
      };
    });
    wrap.querySelectorAll("[data-tts-up]").forEach((b) => {
      b.onclick = () => {
        const i = curTtsOrder.indexOf(b.dataset.ttsUp);
        if (i > 0) { const t = curTtsOrder[i - 1]; curTtsOrder[i - 1] = curTtsOrder[i]; curTtsOrder[i] = t; persistFieldScanPrefs(); renderTtsOrderUI(curTtsOrder.join(","), $("setTtsCustomCol").value); }
      };
    });
    wrap.querySelectorAll("[data-tts-dn]").forEach((b) => {
      b.onclick = () => {
        const i = curTtsOrder.indexOf(b.dataset.ttsDn);
        if (i >= 0 && i < curTtsOrder.length - 1) { const t = curTtsOrder[i + 1]; curTtsOrder[i + 1] = curTtsOrder[i]; curTtsOrder[i] = t; persistFieldScanPrefs(); renderTtsOrderUI(curTtsOrder.join(","), $("setTtsCustomCol").value); }
      };
    });
    // Populate custom column dropdown from all imported extra_json headers
    const sel = $("setTtsCustomCol");
    if (sel) {
      let cols = [];
      try { cols = JSON.parse((typeof api.getDistrictExtraColumns === "function" ? api.getDistrictExtraColumns(0) : "[]") || "[]"); } catch (e) {}
      if (customCol && !cols.includes(customCol)) cols.unshift(customCol);
      sel.innerHTML = `<option value="">（暂不选）</option>` + cols.map((c) => `<option value="${esc(c)}" ${c === customCol ? "selected" : ""}>${esc(c)}</option>`).join("");
    }
  }

  function persistFieldScanPrefs() {
    if (typeof api.saveFieldScanPrefs !== "function") return;
    api.saveFieldScanPrefs(
      $("setAutoPhoto") ? $("setAutoPhoto").checked : true,
      $("setAutoGps") ? $("setAutoGps").checked : true,
      $("setDoubleFrame") ? $("setDoubleFrame").checked : true,
      $("setPrefixEnabled") ? $("setPrefixEnabled").checked : false,
      $("setGlobalPrefixes") ? $("setGlobalPrefixes").value.trim() : "",
      curTtsOrder.join(","),
      $("setTtsCustomCol") ? $("setTtsCustomCol").value : "",
      $("setShowJumpPill") ? $("setShowJumpPill").checked : true
    );
  }

  ["setAutoPhoto", "setAutoGps", "setDoubleFrame", "setShowJumpPill", "setPrefixEnabled", "setGlobalPrefixes", "setTtsCustomCol"].forEach((id) => {
    const el = $(id);
    if (el) el.onchange = () => { persistFieldScanPrefs(); toast("已保存扫码设置"); };
  });
  if ($("btnTestTts")) $("btnTestTts").onclick = () => { persistFieldScanPrefs(); if (typeof api.testTtsBroadcast === "function") api.testTtsBroadcast(); };
  window.onTtsTestPreview = (msg) => toast(msg);
  if ($("btnCleanupPhotos")) {
    $("btnCleanupPhotos").onclick = () => {
      openConfirm("清理全部自动/留证照片", "删除后本机释放空间，不会影响台账与核对结果。确认清理？", "确认清理", () => {
        const n = typeof api.cleanupAllPhotos === "function" ? api.cleanupAllPhotos() : 0;
        toast(`已清理 ${n} 张照片`);
        renderSettings();
      });
    };
  }
  if ($("btnDistrictPrefix")) {
    $("btnDistrictPrefix").onclick = () => {
      if (!state.districtId) return;
      const cur = typeof api.getDistrictPrefixes === "function" ? (api.getDistrictPrefixes(state.districtId) || "") : "";
      openModal("本台区前缀白名单", `
        <div class="muted xs mb8">扫码时若条码不是以下前缀开头，将<b>拒绝录入</b>并语音播报「条码模糊」（多个用逗号分隔；留空跟随全局设置）。</div>
        <input id="mDistPrefix" class="field-input mono" value="${esc(cur)}" placeholder="例如：3730001000000,373000100000" />
        <button type="button" class="btn outline sm block mt8" id="mAutoFillPrefix">按本台区主流前缀自动填入</button>
      `, [
        { label: "清空（跟随全局）", cls: "ghost", onClick: () => {
          if (typeof api.setDistrictPrefixes === "function") api.setDistrictPrefixes(state.districtId, "");
          closeModal(); toast("已恢复跟随全局前缀规则");
        }},
        { label: "保存规则", cls: "primary", onClick: () => {
          if (typeof api.setDistrictPrefixes === "function") api.setDistrictPrefixes(state.districtId, $("mDistPrefix").value.trim());
          closeModal(); toast("已保存本台区前缀规则");
        }}
      ]);
      $("mAutoFillPrefix").onclick = () => {
        const p = typeof api.autoDetectDistrictPrefix === "function" ? api.autoDetectDistrictPrefix(state.districtId) : "";
        if (p) { $("mDistPrefix").value = p; toast("已填入主流前缀：" + p); }
        else toast("本台区记录不足或前缀不一致");
      };
    };
  }

  ["setTts", "setSound", "setVibrate", "setCooldown", "setFuzzy", "setLowConf"].forEach((id) => {
    $(id).onchange = () => {
      api.saveSettings($("setTts").checked, $("setSound").checked, $("setVibrate").checked,
        Number($("setCooldown").value), Number($("setFuzzy").value), Number($("setLowConf").value));
      toast("设置已保存");
    };
  });

  function persistCloudSettings() {
    if (typeof api.saveCloudSettings === "function") {
      api.saveCloudSettings($("setCloudEnabled").checked, $("setCloudAuto").checked,
        $("setBaiduAk").value.trim(), $("setBaiduSk").value.trim());
    }
    renderSettingsBadgeOnly();
  }
  ["setCloudEnabled", "setCloudAuto"].forEach((id) => {
    $(id).onchange = () => { persistCloudSettings(); toast("云端设置已保存"); };
  });
  ["setBaiduAk", "setBaiduSk"].forEach((id) => {
    $(id).onchange = persistCloudSettings;
  });
  $("btnToggleSk").onclick = () => {
    const inp = $("setBaiduSk");
    const show = inp.type === "password";
    inp.type = show ? "text" : "password";
    $("btnToggleSk").textContent = show ? "隐藏" : "显示";
  };
  $("btnSaveTestCloud").onclick = () => {
    const ak = $("setBaiduAk").value.trim();
    const sk = $("setBaiduSk").value.trim();
    $("setCloudEnabled").checked = true;
    persistCloudSettings();
    $("cloudTestStatus").textContent = "正在验证百度云鉴权（不消耗识别次数）...";
    $("cloudTestStatus").style.color = "#475569";
    if (typeof api.testBaiduCloud === "function") api.testBaiduCloud(ak, sk);
  };

  $("btnAddTag").onclick = () => {
    const t = ($("newTagInput").value || "").trim();
    if (!t) return;
    if (!state.cachedTags.includes(t)) {
      state.cachedTags.push(t);
      api.saveTags(JSON.stringify(state.cachedTags));
    }
    $("newTagInput").value = "";
    renderSettings();
  };
  $("btnResetTags").onclick = () => {
    api.resetTags();
    renderSettings();
    toast("已恢复默认标签");
  };
  $("btnWipeAll").onclick = () => {
    openConfirm("彻底清空所有数据", "将永久删除本机所有台区台账、OCR 原图切片、水印照片和已导出报告文件。", "彻底清空", () => {
      api.wipeAllData();
      state.districtId = null;
      resetStageState();
      toast("已彻底清空");
      navigate("home");
    }, true);
  };

  // ===================== MODAL / LIGHTBOX =====================

  function openModal(title, bodyHtml, buttons) {
    $("modalTitle").textContent = title;
    $("modalBody").innerHTML = bodyHtml;
    const foot = $("modalFoot");
    foot.innerHTML = "";
    (buttons || []).forEach((b) => {
      const btn = document.createElement("button");
      btn.className = "btn flex1 " + (b.cls || "ghost");
      btn.textContent = b.label;
      btn.onclick = b.onClick;
      foot.appendChild(btn);
    });
    $("modalBackdrop").hidden = false;
  }

  function openConfirm(title, desc, okText, onOk, danger) {
    openModal(title, `<div class="small mc-confirm-desc">${esc(desc)}</div>`, [
      { label: "取消", cls: "ghost", onClick: closeModal },
      { label: okText, cls: danger ? "danger" : "primary", onClick: () => { closeModal(); onOk(); } }
    ]);
  }

  function closeModal() {
    $("modalBackdrop").hidden = true;
    state.lastActiveModalMeter = null;
  }
  $("modalClose").onclick = closeModal;
  $("modalBackdrop").onclick = (e) => { if (e.target === $("modalBackdrop")) closeModal(); };

  function showLightbox(src) {
    $("lightboxImg").src = src;
    $("lightbox").hidden = false;
  }
  $("lightbox").onclick = () => { $("lightbox").hidden = true; };

  // ===================== DESKTOP MOCK (NON-ANDROID PREVIEW) =====================

  function createMockApi() {
    let districts = [
      { id: 1, name: "东苑小区3号公变台区", note: "1~4号楼表箱", createdAt: Date.now() - 3600000, updatedAt: Date.now() }
    ];
    let meters = [
      { id: 1, districtId: 1, assetNo: "3301018824001122334455", originalOcrNo: "3301018824001122334455", accountNo: "3300123456", address: "1号楼1单元101", status: "MATCHED", verifyMethod: "SCAN", tags: [], remark: "", cropPath: "", lowConfIndices: "", evidencePhotos: [], verifiedAt: Date.now() - 600000 },
      { id: 2, districtId: 1, assetNo: "3301018824001122334466", originalOcrNo: "3301018824001122334466", accountNo: "3300123457", address: "1号楼1单元102", status: "PENDING", verifyMethod: "", tags: [], remark: "", cropPath: "", lowConfIndices: "", evidencePhotos: [], verifiedAt: 0 },
      { id: 3, districtId: 1, assetNo: "3301018824001122334488", originalOcrNo: "3301018824001122334488", accountNo: "3300123458", address: "1号楼2单元201", status: "MISSING", verifyMethod: "", tags: ["找不到/进不去"], remark: "表箱锁死", cropPath: "", lowConfIndices: "", evidencePhotos: [], verifiedAt: 0 }
    ];
    let scans = [
      { id: 101, districtId: 1, scannedAssetNo: "3301018824001122334468", matchType: "SUSPECT", matchedMeterId: 2, sourceDistrictName: "", sourceAccountNo: "", sourceAddress: "", tags: [], remark: "", evidencePhotos: [], scannedAt: Date.now() - 120000, candidate: meters[1] },
      { id: 102, districtId: 1, scannedAssetNo: "3301029912345678901234", matchType: "OTHER_DISTRICT", matchedMeterId: 0, sourceDistrictName: "西湖4号台区", sourceAccountNo: "3300998811", sourceAddress: "西湖苑2栋", tags: ["疑似串台区"], remark: "", evidencePhotos: [], scannedAt: Date.now() - 90000 }
    ];
    const statsOf = (did) => {
      const ms = meters.filter((m) => m.districtId === did);
      const ss = scans.filter((s) => s.districtId === did);
      const matched = ms.filter((m) => m.status === "MATCHED").length;
      return {
        total: ms.length, matched, unverified: ms.length - matched,
        suspect: ss.filter((s) => s.matchType === "SUSPECT").length,
        otherDistrict: ss.filter((s) => s.matchType === "OTHER_DISTRICT").length,
        extra: ss.filter((s) => s.matchType === "EXTRA").length,
        extraTotal: ss.filter((s) => s.matchType !== "SUSPECT").length
      };
    };
    return {
      listDistricts: () => JSON.stringify(districts.map((d) => ({ ...d, stats: statsOf(d.id) }))),
      createDistrict: (n, note) => { const id = Date.now(); districts.unshift({ id, name: n, note, createdAt: id, updatedAt: id }); return id; },
      deleteDistrict: (id) => { districts = districts.filter((d) => d.id !== id); },
      getDistrictStats: (id) => JSON.stringify(statsOf(id)),
      queryMeters: (did, f, q) => JSON.stringify(meters.filter((m) => m.districtId === did
        && (f === "all" || (f === "matched" && m.status === "MATCHED") || (f === "unverified" && m.status !== "MATCHED"))
        && (!q || m.assetNo.includes(q) || m.accountNo.includes(q) || m.address.includes(q)))),
      queryMetersFiltered: (did, f, tf, q) => mockApi.queryMeters(did, f, q),
      queryUnmatchedScans: (did, f) => JSON.stringify(scans.filter((s) => s.districtId === did && (f === "suspect" ? s.matchType === "SUSPECT" : s.matchType !== "SUSPECT"))),
      globalSearch: (q) => JSON.stringify(meters.filter((m) => m.assetNo.includes(q) || m.accountNo.includes(q) || m.address.includes(q)).map((m) => ({ ...m, districtName: "东苑小区3号公变台区" }))),
      updateMeterDetails: (id, a, acc, addr, st, t, rm) => { const m = meters.find((x) => x.id === id); if (m) { m.assetNo = a; m.accountNo = acc; m.address = addr; m.status = st; m.tags = JSON.parse(t || "[]"); m.remark = rm; } },
      confirmFuzzyMatch: (did, no, mid) => { const m = meters.find((x) => x.id === mid); if (m) { m.assetNo = no; m.status = "MATCHED"; m.verifyMethod = "FUZZY_CONFIRMED"; m.verifiedAt = Date.now(); } scans = scans.filter((s) => s.scannedAssetNo !== no); return JSON.stringify(statsOf(did)); },
      rejectFuzzyMatch: (did, no) => { const s = scans.find((x) => x.scannedAssetNo === no); if (s) s.matchType = "EXTRA"; return JSON.stringify({ resultType: "EXTRA" }); },
      updateScanRecordDetails: (id, t, rm) => { const s = scans.find((x) => x.id === id); if (s) { s.tags = JSON.parse(t || "[]"); s.remark = rm; } },
      deleteScanRecord: (id) => { scans = scans.filter((s) => s.id !== id); },
      startScanner: () => toast("桌面预览模式：请在 Android 手机安装 APK 使用连续扫码"),
      resetOcrStage: () => {},
      setOcrBands: () => {},
      captureOcrPhoto: () => toast("桌面预览模式：请使用真机拍照"),
      pickOcrImages: () => toast("桌面预览模式：请使用真机选图"),
      pickTableFile: () => toast("桌面预览模式：请使用真机选文件"),
      parsePastedText: (t) => JSON.stringify({ pagesScanned: 1, added: 1, deduped: 0, dominantPrefix: "33010188", total: 1, rows: [{ assetNo: t.replace(/\D/g, "").slice(0, 22), accountNo: "3300112233", address: "预览地址", validLength: t.replace(/\D/g, "").length === 22, needsReview: t.replace(/\D/g, "").length !== 22, lowConfIndices: "", warning: "" }] }),
      commitImportRows: () => JSON.stringify({ inserted: 1, updated: 0 }),
      captureEvidencePhoto: () => toast("桌面预览模式：请在真机拍照"),
      exportAndShare: (did, fmt) => toast(`预览模式：将导出 ${fmt} 报告`),
      getSettings: () => JSON.stringify({ tts: true, sound: true, vibrate: true, cooldownMs: 2000, fuzzyDistance: 2, lowConfThreshold: 0.85, tags: state.cachedTags, storageBytes: 245760, hasNetworkPermission: true, requestedPermissions: ["android.permission.CAMERA", "android.permission.VIBRATE", "android.permission.INTERNET"], cloudEnabled: false, cloudAutoReview: true, cloudFullMode: false, ocrEngineMode: "local", baiduApiKey: "", baiduSecretKey: "", cloudReady: false }),
      saveCloudSettings: () => {},
      setCloudFullMode: () => {},
      setOcrEngineMode: () => {},
      testBaiduCloud: () => window.onCloudTestResult({ ok: false, msg: "桌面预览模式" }),
      reprocessLastWithBaiduCloud: () => toast("桌面预览模式"),
      saveSettings: () => {},
      queryBoxGroups: () => "[]",
      batchSkipMeters: () => 0,
      previewIncrementalImport: () => "{}",
      commitSplitImport: () => "{}",
      loadTableSheetPreview: () => {},
      applyTableMapping: () => {},
      saveTags: (j) => { state.cachedTags = JSON.parse(j || "[]"); },
      resetTags: () => {},
      wipeAllData: () => { districts = []; meters = []; scans = []; }
    };
  }

  // Boot
  if ($("btnPullFromLookup")) {
    $("btnPullFromLookup").onclick = () => {
      if (typeof api.listSourceAreas !== "function") { toast("请在电能表速查 App 内使用"); return; }
      let areas = [];
      try { areas = JSON.parse(api.listSourceAreas() || "[]"); } catch (e) {}
      if (!areas.length) { toast("速查库暂无台区数据，请先在速查中导入台账"); return; }
      const html = `
        <input id="mcAreaFilter" class="field-input" placeholder="搜索台区名称..." style="margin-bottom:8px;" />
        <div id="mcAreaPickList" style="max-height:52vh;overflow-y:auto;display:flex;flex-direction:column;gap:6px;"></div>
      `;
      openModal("从电能表速查拉取台区", html, []);
      const renderPick = (q) => {
        const box = $("mcAreaPickList");
        const needle = String(q || "").trim().toLowerCase();
        const filtered = areas.filter((a) => !needle || String(a.area || "").toLowerCase().includes(needle)).slice(0, 100);
        if (!filtered.length) { box.innerHTML = `<div class="muted" style="padding:16px;text-align:center;">未匹配到台区</div>`; return; }
        box.innerHTML = filtered.map((a) => `
          <button type="button" class="btn outline block" data-pick-area="${esc(a.area)}" style="display:flex;justify-content:space-between;align-items:center;text-align:left;padding:10px 12px;">
            <span style="font-weight:700;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${esc(a.area)}</span>
            <span class="badge blue" style="flex-shrink:0;margin-left:8px;">${Number(a.totalCount || 0)} 户</span>
          </button>
        `).join("");
        box.querySelectorAll("[data-pick-area]").forEach((b) => {
          b.onclick = () => {
            closeModal();
            toast("正在拉取 " + b.dataset.pickArea + " …");
            api.pullSourceArea(b.dataset.pickArea);
          };
        });
      };
      renderPick("");
      $("mcAreaFilter").oninput = (e) => renderPick(e.target.value);
    };
  }
  window.onAutoOpenPulledDistrict = (p) => {
    if (!p || !p.districtId) return;
    toast(`已从速查同步「${p.districtName}」：新增 ${p.inserted || 0}，更新 ${p.updated || 0}（保留已有进度）`);
    state.districtId = p.districtId;
    state.districtName = p.districtName || "";
    state.filter = "all";
    state.typeFilter = "";
    navigate("workspace");
  };
  window.onAutoOpenView = (viewName) => {
    if (viewName === "settings") {
      navigate("settings");
      setTimeout(() => {
        const card = document.querySelector("#view-settings .cloud-card");
        if (card) {
          card.scrollIntoView({ behavior: "smooth", block: "center" });
          card.style.transition = "box-shadow .25s ease, border-color .25s ease";
          card.style.boxShadow = "0 0 0 3px var(--ts-primary-ring)";
          card.style.borderColor = "var(--ts-primary)";
          setTimeout(() => { card.style.boxShadow = ""; card.style.borderColor = ""; }, 1600);
        }
      }, 120);
    }
  };
  loadTags();
  let initialView = "home";
  try {
    const sp = new URLSearchParams(window.location.search || "");
    if (sp.get("view") === "settings") initialView = "settings";
  } catch (e) {}
  if (initialView === "settings") window.onAutoOpenView("settings");
  else navigate("home");
})();
