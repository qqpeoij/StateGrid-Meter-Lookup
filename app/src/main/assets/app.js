(function(){
  'use strict';
  const $=id=>document.getElementById(id), esc=s=>String(s==null?'':s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  const icon=name=>'<svg aria-hidden="true"><use href="#i-'+name+'"/></svg>';
  const modeLabels={all:'全部',account:'户号',name:'户名',asset:'电表资产号',box:'表箱资产号',boxExact:'表箱查询',scan:'扫码查询',tail:'尾号快查'};
  // Use the native local state store, and remove the obsolete browser state.
  try{localStorage.removeItem('tongshi-state-v1')}catch(e){}
  const FONT_SCALES={compact:'小号',normal:'标准',medium:'偏大',large:'大字号',xlarge:'超大'};
  const emptyAdvanced=()=>({conditions:[],allFields:false,onlyNoted:false,missingPhone:false,missingBoxPos:false,statusOk:false,statusIssue:false,statusReplace:false,statusFault:false,statusUnreachable:false,tagFilter:''});
  const CAT_META={
    pv:{label:'光伏',cls:'pv'},
    ev:{label:'充电桩',cls:'ev'},
    irrig:{label:'排灌',cls:''},
    shop:{label:'商铺',cls:''},
    pub:{label:'公共',cls:''}
  };
  // === Declarative Extension Registries (v5.0) ===
  const HOME_BADGE_REGISTRY=[
    {id:'voltage',label:'电压等级（交流220V/380V）'},
    {id:'gps',label:'已定位'},
    {id:'cats',label:'分类徽章（光伏/充电桩/排灌/商铺/公共）'},
    {id:'task',label:'今日任务（点击直改）'}
  ];
  const DETAIL_ACTION_REGISTRY=[
    {id:'ovital',label:'奥维查看',shortLabel:'奥维查看',defState:'outer'},
    {id:'gps',label:'更新/记录坐标',shortLabel:'更新坐标',defState:'outer'},
    {id:'task',label:'今日任务标签',shortLabel:'今日任务',defState:'outer'},
    {id:'nav',label:'高德导航（底栏已常驻）',shortLabel:'高德导航',defState:'menu'},
    {id:'photo',label:'拍照留证（底栏已常驻）',shortLabel:'拍照留证',defState:'menu'},
    {id:'sms',label:'快捷话术',shortLabel:'快捷话术',defState:'menu'},
    {id:'tags',label:'管理分类标签',shortLabel:'分类标签',defState:'menu'}
  ];
  const DETAIL_SLOT_REGISTRY=[
    {id:'profile',label:'户名与台区头部',locked:true},
    {id:'actions',label:'顶部快捷按钮区',locked:false},
    {id:'badges',label:'电压 / 分类 / 任务标签',locked:false},
    {id:'gpsMap',label:'GPS 坐标与紧凑小地图',locked:false},
    {id:'primaryKeys',label:'户号 / 电表 / 同箱表箱',locked:true},
    {id:'allFields',label:'完整用户资料',locked:false},
    {id:'note',label:'本地备注与巡检状态',locked:false},
    {id:'boxShared',label:'表箱共享档案（同箱互通）',locked:false}
  ];
  const EXCLUDE_CARD_COLS=new Set(['户名','用户名称','客户名称','标准户名','户号','用户编号','客户编号','资产号','电表资产号','电能表资产号','表箱资产号','电表箱资产号','行','列','箱内位置','手机号','手机号码','联系电话','电话']);
  const DEFAULT_TASK_TAGS=['换表','查线损','查费控','换表箱'];
  function defaultUiPrefs(){
    const actMap={};
    DETAIL_ACTION_REGISTRY.forEach(a=>{actMap[a.id]=a.defState;});
    const slotVis={};
    DETAIL_SLOT_REGISTRY.forEach(s=>{slotVis[s.id]=true;});
    return {
      homeBuiltins:{voltage:true,gps:true,cats:true,task:true},
      homeWrap:true,
      homeBoolShort:true,
      homeDbCols:[],
      detailActionOrder:DETAIL_ACTION_REGISTRY.map(a=>a.id),
      detailActionState:actMap,
      detailCompactTags:true,
      detailSlotOrder:DETAIL_SLOT_REGISTRY.map(s=>s.id),
      detailSlotVisible:slotVis
    };
  }
  function getUiPrefs(){
    const def=defaultUiPrefs();
    const cur=(state.uiPrefs&&typeof state.uiPrefs==='object')?state.uiPrefs:{};
    const actOrder=Array.isArray(cur.detailActionOrder)?cur.detailActionOrder.filter(id=>DETAIL_ACTION_REGISTRY.some(a=>a.id===id)):[];
    DETAIL_ACTION_REGISTRY.forEach(a=>{if(!actOrder.includes(a.id))actOrder.push(a.id);});
    const slotOrder=Array.isArray(cur.detailSlotOrder)?cur.detailSlotOrder.filter(id=>DETAIL_SLOT_REGISTRY.some(s=>s.id===id)):[];
    DETAIL_SLOT_REGISTRY.forEach(s=>{if(!slotOrder.includes(s.id))slotOrder.push(s.id);});
    return {
      homeBuiltins:Object.assign({},def.homeBuiltins,cur.homeBuiltins||{}),
      homeWrap:cur.homeWrap!==false,
      homeBoolShort:cur.homeBoolShort!==false,
      homeDbCols:Array.isArray(cur.homeDbCols)?cur.homeDbCols.map(x=>String(x||'').trim()).filter(Boolean):[],
      detailActionOrder:actOrder,
      detailActionState:Object.assign({},def.detailActionState,cur.detailActionState||{}),
      detailCompactTags:cur.detailCompactTags!==false,
      detailSlotOrder:slotOrder,
      detailSlotVisible:Object.assign({},def.detailSlotVisible,cur.detailSlotVisible||{})
    };
  }
  function saveUiPrefs(next){
    state.uiPrefs=next;
    save();
    if(ready&&window.TSBridge&&window.TSBridge.available()){
      window.TSBridge.call('card.setCols',{colsCsv:(next.homeDbCols||[]).join(',')}).catch(()=>{});
    }
  }
  function getCustomTaskTags(){
    return normalizeTagArray(state.customTaskTags,DEFAULT_TASK_TAGS);
  }
  function formatCardColChip(colName,val,boolShort){
    const s=String(val==null?'':val).trim();
    if(!s||s==='#N/A'||s==='-')return '';
    if(boolShort&&/^是否/.test(colName)){
      const label=colName.replace(/^是否/,'');
      if(/^(是|1|y|yes|true|有)$/i.test(s))return label;
      if(/^(否|0|n|no|false|无)$/i.test(s))return '';
      return label+':'+(s.length>8?s.slice(0,8)+'…':s);
    }
    return s.length>10?s.slice(0,10)+'…':s;
  }
  function renderTagChipsHtml(tags,hasGps,voltage,raw,rowIdx,inlineOnly){
    const p=getUiPrefs(),hb=p.homeBuiltins,parts=[];
    if(hb.voltage!==false){
      const v=String(voltage==null?'':voltage).trim();
      if(v&&v!=='#N/A')parts.push('<span class="ts-chip volt">'+esc(v)+'</span>');
    }
    if(hb.gps!==false&&hasGps)parts.push('<span class="ts-chip gps">已定位</span>');
    if(hb.task!==false&&raw&&raw.inTask){
      const tLbl=raw.taskTags?('任务·'+raw.taskTags):'今日任务';
      parts.push('<span role="button" tabindex="0" class="ts-chip task-btn" data-home-task-row="'+Number(rowIdx)+'" aria-label="编辑今日任务">'+esc(tLbl)+'</span>');
    }
    if(hb.cats!==false){
      const arr=Array.isArray(tags)?tags:[];
      arr.forEach(k=>{if(k==='three')return;const m=CAT_META[k]||{label:k,cls:''};parts.push('<span class="ts-chip '+m.cls+'">'+esc(m.label)+'</span>');});
    }
    const cf=(raw&&raw.cardFields&&typeof raw.cardFields==='object')?raw.cardFields:null;
    if(cf&&p.homeDbCols.length){
      p.homeDbCols.forEach(col=>{
        if(cf[col]==null)return;
        const txt=formatCardColChip(col,cf[col],p.homeBoolShort);
        if(txt)parts.push('<span class="ts-chip col">'+esc(txt)+'</span>');
      });
    }
    if(inlineOnly)return parts.join('');
    return parts.length?'<div class="ts-badge-row'+(p.homeWrap?'':' nowrap-scroll')+'">'+parts.join('')+'</div>':'';
  }
  const STATUS_LABELS={ok:'已核实',replace:'待换表',fault:'表计故障',unreachable:'用户失联',issue:'待消缺'};
  function statusLabelText(st){return STATUS_LABELS[String(st||'')]||'';}
  function statusBadgeHtml(st){const k=String(st||'');const lbl=STATUS_LABELS[k];return lbl?'<span class="status-badge '+esc(k)+'">'+lbl+'</span>':'';}
  const DEFAULT_CUSTOM_TAGS={
    tool:['🪜 较高需带梯子','🔑 挂锁/需三角钥匙','🛠 箱门损坏/变形','🐝 蜂窝/树枝遮挡','⚡ 封印缺失'],
    mount:['外墙明显处','胡同内拐角','电杆上','院内(需叫门)','楼道/地下室'],
    visit:['🏠 常年外出无人','📅 仅周末/晚上有人','👴 老人独居(敲门慢等)','🐕 院内有狗注意','📵 原号停机(见备用号)']
  };
  function normalizeTagArray(arr,fallback){
    if(!Array.isArray(arr))return fallback.slice();
    const out=[],seen=new Set();
    for(const item of arr){
      const t=String(item==null?'':item).trim().slice(0,28);
      if(!t||seen.has(t))continue;
      seen.add(t);out.push(t);
      if(out.length>=24)break;
    }
    return out;
  }
  function normalizeCustomTags(raw){
    const src=raw&&typeof raw==='object'?raw:{};
    return {
      tool:normalizeTagArray(src.tool,DEFAULT_CUSTOM_TAGS.tool),
      mount:normalizeTagArray(src.mount,DEFAULT_CUSTOM_TAGS.mount),
      visit:normalizeTagArray(src.visit,DEFAULT_CUSTOM_TAGS.visit)
    };
  }
  const SKINS={cobalt:'工业深蓝',green:'国网绿',iron:'强光铁黑'};
  function normalizeSkin(v){return SKINS[v]?v:'cobalt';}
  const state={query:'',mode:'all',tab:'query',detailId:null,scroll:0,databaseId:'',fields:[],advanced:emptyAdvanced(),theme:'light',skin:'cobalt',highContrast:false,fontScale:'normal',fontScaleUserSet:false,autoCollapse:true,defaultAllFields:false,dialNudge:true,boxFlipRows:true,boxFlipRowsUserSet:false,boxCopyFull:false,recentQueriesByDb:{},customFieldTags:null,detailOuterTools:null,customTaskTags:null,surveySpecs:null,surveyBoxTags:null,surveySlotTags:null,surveyStrictPrefix:false,lastSurveySpec:null,uiPrefs:null};
  const DEFAULT_SEARCH_PLACEHOLDER='搜户名 / 户号 / 电表尾号 / 表箱号';
  const MAX_RECENT_QUERIES=12;
  let ready=false,initializing=false,stateLoaded=false,statsLoaded=false,initialState={},requestSequence=0,generation=0,latestSearch='',latestDetail='',latestHistory='',latestStats='',latestDatabases='',latestDiagnostics='',latestMigrate='',latestSwitch='',latestDelete='',latestRename='',latestSuggest='',latestAdvCount='',latestPresets='',latestNote='',latestOtherDb='',latestDiff='',latestTasks='',taskFilter='all',taskTagFilter='',taskAddRecord=null,taskAddSelected=new Set(),tasksData=null,activePhoto=null,activeNotice=null,onboardingSlide=0,appLockState={enabled:false,biometric:true,biometricSupported:false},permStatus={camera:false,location:false,audio:false,storage:true,allGranted:false},detailEditMode=false,activeFieldEdit=null,activeBoxProfileKey='',selectedBoxProfileTags=new Set(),activeBoxPhotoKey='',activeBoxSummary=null,lastRequestedBoxSummaryKey='',currentRows=[],currentDetail=null,total=0,more=false,loading=false,importing=false,switching=false,historyRows=[],allDatabases=[],stats={},diagnosticsData=null,otherDbMatches=[],diffData=null,diffActiveTab='added',noteModalStatus='',timer=null,spinnerTimer=null,saveTimer=null,recentSettleTimer=null,isComposing=false,searchInputFocused=false,toastTimer=null,suggestTimer=null,suggestBlurTimer=null,countTimer=null,restoreScroll=null,requests={},provider='wechat',pendingImport=false,appOpenedPending=false,lastAppOpenToken='',pendingBarcode='',lastScanFromPhoto=false,lastBatchFromPhoto=false,pendingBatch=null,lastBatchCodes=[],resultContext={matchType:'',boxAsset:'',totalScanned:0,matchedBoxes:[],boxAudits:[],unmatched:[]},homeChromeCollapsed=false,chromeScrollFrame=0,chromeAnimating=false,chromeAnimTimer=0,chromeAnimToken=0,activeSuggest=null,suppressSuggestFocusOnce=false,suggestTouchMoved=false,suggestMultiMode={},filterPresets=[],boxHighlightId=null,boxHighlightScrolled=false,inputModalHandler=null,modalReturnFocus=null,advPreviewTotal=null,dialNudgeActive=false,confirmHandler=null,nativeSettings={scanBeepEnabled:true,scanSoundLoud:true,scanAudioStream:'media',scanVibrateEnabled:true,scanDefaultTorch:false,scanCloseupZoom:false,autoCheckUpdate:true,scanTtsEnabled:true,scanTtsFields:'name,tail',scanTtsTailLen:5,autoScanGps:true,webDavConfigured:false,webDavUrl:'',webDavUser:'',webDavPassMasked:'',webDavHasKey:false,webDavAutoSync:true,webDavLastSyncAt:0,webDavAuthor:'',webDavPendingUpload:false,amapKey:'',amapKeySet:false,amapKeyMasked:'',baiduOcrEnabled:false,baiduOcrHasKeys:false,baiduOcrConfigured:false,baiduApiKeyMasked:'',batchCooldownMs:1800,preserveOnBackground:true,mediaMuted:false,streamMuted:false,streamPercent:80,alarmStream:false};
  function getCustomTags(){return normalizeCustomTags(state.customFieldTags);}
  function setCustomTags(next,syncCloud){
    state.customFieldTags=normalizeCustomTags(next);
    renderCustomTagsSettings();
    save();
    if(syncCloud&&ready)send('saveCustomTagsSync',[JSON.stringify(state.customFieldTags)]);
  }
  function renderPermissionsCard(){
    const host=$('perm-status-list'),btn=$('btn-request-missing-perms');
    if(host){
      let html='<span class="perm-badge '+(permStatus.camera?'ok':'miss')+'">相机：'+(permStatus.camera?'已开启':'未开启')+'</span>'
        +'<span class="perm-badge '+(permStatus.location?'ok':'miss')+'">定位：'+(permStatus.location?'已开启':(permStatus.coarseOnlyLocation?'仅模糊位置':'未开启'))+'</span>'
        +'<span class="perm-badge '+(permStatus.audio?'ok':'miss')+'">麦克风：'+(permStatus.audio?'已开启':'未开启')+'</span>';
      if(permStatus.storage===false)html+='<span class="perm-badge miss">存储：未开启</span>';
      host.innerHTML=html;
    }
    if(btn){
      btn.textContent=permStatus.allGranted?'全部权限已开启':'一键开启缺失权限';
    }
    if(typeof updateSettingsCategorySummaries==='function')updateSettingsCategorySummaries();
  }
  const settingsTagsEditing={tool:false,mount:false,visit:false,task:false};
  function renderCustomTagsSettings(){
    const tags=getCustomTags();
    ['tool','mount','visit'].forEach(cat=>{
      const host=$('custom-tags-'+cat);
      if(!host)return;
      const list=tags[cat]||[];
      const ed=!!settingsTagsEditing[cat];
      host.className='ts-jchip-group'+(ed?' editing':'');
      if(!list.length){host.innerHTML='<span class="box-loc-note">当前暂无标签，可在下方输入添加</span>';return;}
      host.innerHTML=list.map((t,idx)=>'<span class="ts-jchip" data-jchip-idx="'+idx+'" role="button" tabindex="0">'+esc(t)
        +'<button type="button" class="ts-jchip-x" data-jchip-del="'+idx+'" aria-label="删除标签 '+esc(t)+'">×</button></span>').join('')
        +(ed?'<button type="button" class="ts-jchip-done" data-done-tag-cat="'+cat+'">✓ 完成</button>':'');
      bindJiggleChipGroup(host,{
        editing:ed,
        onEnterEdit:()=>{settingsTagsEditing[cat]=true;renderCustomTagsSettings();},
        onToggle:()=>{toast('长按标签进入摇晃编辑后可点右上角 × 删除');},
        onDelete:idx=>{
          const cur=getCustomTags();
          if(!Array.isArray(cur[cat]))return;
          const rm=cur[cat][idx];
          cur[cat].splice(idx,1);
          setCustomTags(cur,true);
          toast('已删除标签：'+(rm||''));
        }
      });
      const doneBtn=host.querySelector('[data-done-tag-cat]');
      if(doneBtn)doneBtn.onclick=()=>{settingsTagsEditing[cat]=false;renderCustomTagsSettings();};
    });
  }
  function syncDetailEditToggle(){
    const btn=$('detail-edit-toggle');
    if(!btn)return;
    btn.classList.toggle('active',!!detailEditMode);
    btn.setAttribute('aria-pressed',String(!!detailEditMode));
    btn.textContent=detailEditMode?'完成':'修改';
  }
  function saveNow(){clearTimeout(saveTimer);saveTimer=null;if(ready&&!importing&&!switching)native('saveState',[JSON.stringify(state)])}
  function save(){if(!ready||importing||switching)return;clearTimeout(saveTimer);saveTimer=setTimeout(saveNow,450)}
  function getRecentQueries(){
    if(!state.databaseId)return [];
    const map=state.recentQueriesByDb&&typeof state.recentQueriesByDb==='object'?state.recentQueriesByDb:(state.recentQueriesByDb={});
    return Array.isArray(map[state.databaseId])?map[state.databaseId]:[];
  }
  function pushRecentQuery(rawQ,mode){
    if(!state.databaseId)return;
    const q=String(rawQ==null?'':rawQ).trim();
    if(!q||q.length>40)return;
    // Skip single Latin composition letters like "l" while keeping single Chinese characters or >=2 char queries
    if(q.length===1&&/^[A-Za-z0-9]$/.test(q))return;
    const m=(mode&&mode!=='scan'&&mode!=='boxExact'&&modeLabels[mode])?mode:'all';
    const map=state.recentQueriesByDb&&typeof state.recentQueriesByDb==='object'?state.recentQueriesByDb:(state.recentQueriesByDb={});
    const prev=Array.isArray(map[state.databaseId])?map[state.databaseId]:[];
    const low=q.toLowerCase();
    const next=[{q,mode:m}].concat(prev.filter(it=>it&&String(it.q||'').trim().toLowerCase()!==low)).slice(0,MAX_RECENT_QUERIES);
    map[state.databaseId]=next;
    renderQuickHistoryBar();
    save();
  }
  function syncRecentFromHistoryRows(rows){
    if(!state.databaseId||!Array.isArray(rows)||!rows.length)return;
    const map=state.recentQueriesByDb&&typeof state.recentQueriesByDb==='object'?state.recentQueriesByDb:(state.recentQueriesByDb={});
    if(Object.prototype.hasOwnProperty.call(map,state.databaseId))return;
    const cur=[];
    const seen=new Set();
    for(const h of rows){
      if(cur.length>=MAX_RECENT_QUERIES)break;
      const q=String(field(h,['query','q','keyword'])||field(h,['name','customerName'])||'').trim();
      if(!q||q.length>40||(q.length===1&&/^[A-Za-z0-9]$/.test(q)))continue;
      const low=q.toLowerCase();
      if(seen.has(low))continue;
      seen.add(low);
      const rawM=field(h,['mode','type'],'all');
      const m=(rawM&&rawM!=='scan'&&rawM!=='boxExact'&&modeLabels[rawM])?rawM:'all';
      cur.push({q,mode:m});
    }
    map[state.databaseId]=cur;
    renderQuickHistoryBar();
  }
  function removeRecentQueryAt(idx){
    if(!state.databaseId)return;
    const list=getRecentQueries().slice();
    if(idx<0||idx>=list.length)return;
    list.splice(idx,1);
    state.recentQueriesByDb[state.databaseId]=list;
    renderQuickHistoryBar();
    save();
  }
  function clearRecentQueries(){
    if(!state.databaseId)return;
    state.recentQueriesByDb[state.databaseId]=[];
    renderQuickHistoryBar();
    save();
  }
  function renderQuickHistoryBar(){
    const bar=$('quick-history-bar');
    if(!bar)return;
    const list=getRecentQueries();
    const show=ready&&!!state.databaseId&&list.length>0&&(!state.query.trim()||searchInputFocused);
    bar.classList.toggle('hidden',!show);
    if(!show)return;
    bar.innerHTML='<span class="qh-label">历史</span><div class="qh-chips">'+list.map((it,idx)=>'<span class="qh-chip"><button type="button" class="qh-chip-apply" data-qh-idx="'+idx+'" title="点击直接搜索 '+esc(it.q)+'">'+esc(it.q)+'</button><button type="button" class="qh-chip-del" data-qh-del="'+idx+'" aria-label="移除 '+esc(it.q)+'">×</button></span>').join('')+'</div><button type="button" class="qh-clear" id="qh-clear-all">清空</button>';
    bar.querySelectorAll('[data-qh-idx]').forEach(btn=>{
      btn.addEventListener('mousedown',e=>e.preventDefault());
      btn.onclick=()=>{
        const item=list[Number(btn.dataset.qhIdx)];
        if(!item)return;
        clearTimeout(timer);clearTimeout(recentSettleTimer);
        state.query=item.q;
        if(item.mode&&item.mode!=='all'&&modeLabels[item.mode])state.mode=item.mode;
        else if(state.mode==='scan'||state.mode==='boxExact')state.mode='all';
        $('search-input').value=state.query;
        searchInputFocused=false;
        $('search-input').blur();
        updateFilters();
        renderQuickHistoryBar();
        pushRecentQuery(item.q,state.mode);
        search(false);
      };
    });
    bar.querySelectorAll('[data-qh-del]').forEach(btn=>{
      btn.addEventListener('mousedown',e=>e.preventDefault());
      btn.onclick=e=>{e.stopPropagation();removeRecentQueryAt(Number(btn.dataset.qhDel));};
    });
    const clr=$('qh-clear-all');
    if(clr){
      clr.addEventListener('mousedown',e=>e.preventDefault());
      clr.onclick=()=>clearRecentQueries();
    }
  }
  function toast(message,opts){if(window.TSUI&&typeof window.TSUI.toast==='function'){window.TSUI.toast(message,opts);return}$('toast').textContent=message;$('toast').classList.remove('hidden');clearTimeout(toastTimer);toastTimer=setTimeout(()=>$('toast').classList.add('hidden'),3200)}
  function field(obj,names,fallback){for(const key of names){if(obj&&obj[key]!=null)return String(obj[key]);}return fallback||''}
  function phoneNumber(value){return typeof value==='string'&&/^\+?[0-9]{5,20}$/.test(value)?value:''}
  const PLACEHOLDER_CELLS=new Set(['#n/a','n/a','na','null','none','-','--','—','/','无','空','暂无','未填']);
  function cleanCellVal(v){const s=String(v==null?'':v).trim();return (!s||PLACEHOLDER_CELLS.has(s.toLowerCase()))?'':s;}
  function cleanBoxVal(v){const s=cleanCellVal(v);return s==='0'?'':s;}
  function normalize(r){const rawName=cleanCellVal(field(r,['name','customerName','户名','用户名称'],''));return {raw:r,id:r.id==null?r._id:r.id,name:rawName||'未填写户名',account:field(r,['account','accountNo','customerNo','户号']),area:cleanCellVal(field(r,['area','station','台区','台区名称'])),asset:field(r,['asset','assetNo','资产号','电表资产号']),boxAsset:cleanBoxVal(field(r,['boxAsset','boxAssetNo','表箱资产号'])),boxRow:cleanCellVal(field(r,['boxRow','行'])),boxColumn:cleanCellVal(field(r,['boxColumn','列'])),phone:phoneNumber(r.phone)}}
  function positionPart(value,unit){const raw=String(value||'').trim();if(!raw)return '';return (raw.startsWith('第')?'':'第')+raw+(raw.endsWith(unit)?'':unit)}
  function boxPosition(record){return [positionPart(record.boxRow,'行'),positionPart(record.boxColumn,'列')].filter(Boolean).join(' · ')||'行列未填写'}
  function positionMissing(record){return !record.boxRow&&!record.boxColumn}
  function normalizeFontScale(v){return FONT_SCALES[v]?v:'normal'}
  const TTS_FIELD_ORDER=['pos','name','tail','account','area','issue'];
  function getTtsFieldSet(){
    const raw=String(nativeSettings.scanTtsFields||'name,tail');
    const set=new Set(raw.split(',').map(s=>s.trim().toLowerCase()).filter(s=>TTS_FIELD_ORDER.indexOf(s)>=0));
    if(!set.size){set.add('name');set.add('tail');}
    return set;
  }
  function getTtsTailLen(){const n=Number(nativeSettings.scanTtsTailLen||5);return n<=4?4:(n>=6?6:5);}
  function formatSpokenDigits(str,len){
    const chars=Array.from(String(str||'').replace(/\s+/g,''));
    if(!chars.length)return '';
    return chars.slice(-len).join(' ');
  }
  function buildScanTtsText(top,rawRow){
    if(!top)return '';
    const fields=getTtsFieldSet(),len=getTtsTailLen(),parts=[];
    if(fields.has('pos')&&top.boxRow&&top.boxColumn)parts.push(top.boxRow+'行'+top.boxColumn+'列');
    if(fields.has('name')&&top.name)parts.push(top.name);
    if(fields.has('tail')&&top.asset)parts.push('尾号 '+formatSpokenDigits(top.asset,len));
    if(fields.has('account')&&top.account)parts.push('户号 '+formatSpokenDigits(top.account,len));
    if(fields.has('area')&&top.area)parts.push(top.area);
    if(fields.has('issue')&&String(rawRow&&rawRow.noteStatus||'')==='issue')parts.push('注意待消缺户');
    return parts.join('，');
  }
  function setPill(id,on,onLabel,offLabel){
    const el=$(id);if(!el)return;
    el.textContent=on?onLabel:offLabel;
    el.classList.toggle('active',!!on);
    el.setAttribute('aria-pressed',String(!!on));
  }
  function getNetServiceStates(){
    const davOn=!!nativeSettings.webDavConfigured;
    const amapOn=!!nativeSettings.amapKeySet;
    const bdOn=!!nativeSettings.baiduOcrConfigured;
    const bdPaused=!bdOn&&!!nativeSettings.baiduOcrHasKeys;
    return {davOn,amapOn,bdOn,bdPaused,activeCount:(davOn?1:0)+(amapOn?1:0)+(bdOn?1:0)};
  }
  function renderNetStatusPill(){
    const pill=$('net-status-pill'),txt=$('net-status-text');
    if(!pill||!txt)return;
    const {davOn,amapOn,bdOn}=getNetServiceStates();
    const scale=normalizeFontScale(state.fontScale);
    const compact=scale==='large'||scale==='xlarge'||(window.innerWidth>0&&window.innerWidth<=360);
    pill.classList.remove('state-webdav','state-service','state-offline');
    if(davOn){
      pill.classList.add('state-webdav');
      txt.textContent=compact?'WebDAV':'外部 WebDAV';
    }else if(amapOn&&bdOn){
      pill.classList.add('state-service');
      txt.textContent='联网服务';
    }else if(amapOn){
      pill.classList.add('state-service');
      txt.textContent='高德在线';
    }else if(bdOn){
      pill.classList.add('state-service');
      txt.textContent='识图在线';
    }else{
      pill.classList.add('state-offline');
      txt.textContent='离线';
    }
    if($('net-status-modal')&&!$('net-status-modal').classList.contains('hidden'))renderNetStatusModal();
  }
  function renderNetStatusModal(){
    const {davOn,amapOn,bdOn,bdPaused,activeCount}=getNetServiceStates();
    const banner=$('net-modal-banner');
    if(banner){
      banner.className='net-modal-banner '+(activeCount>0?'is-online':'is-offline');
      banner.textContent=activeCount>0
        ?('当前已有 '+activeCount+' / 3 项联网增强服务在线，点击右侧可管理或补全其余服务。')
        :'当前 3 项联网增强服务均未配置（核心台账与本地查表不受影响），可按需点击下方按钮前往配置：';
    }
    const setSvcRow=(badgeId,subId,btnId,mode,subTxt,goTxt,mgrTxt)=>{
      const b=$(badgeId),s=$(subId),btn=$(btnId);
      if(b){
        b.className='net-svc-badge '+(mode==='on'?'on':(mode==='paused'?'paused':'off'));
        b.textContent=mode==='on'?'在线':(mode==='paused'?'已停用':'未配置');
      }
      if(s)s.textContent=subTxt;
      if(btn)btn.textContent=mode==='off'?goTxt:mgrTxt;
    };
    setSvcRow(
      'net-row-webdav-badge','net-row-webdav-sub','net-go-webdav',
      davOn?'on':'off',
      davOn?('已连接：'+String(nativeSettings.webDavUser||nativeSettings.webDavUrl||'坚果云目录')):'班组加密同步 GPS 坐标、备注与档案',
      '去配置','管理'
    );
    setSvcRow(
      'net-row-amap-badge','net-row-amap-sub','net-go-amap',
      amapOn?'on':'off',
      amapOn?('已配置 Key（'+String(nativeSettings.amapKeyMasked||'****')+'）· 地标与小地图已解锁'):'中文地标水印、逆地理与表箱静态小地图',
      '去配置','管理'
    );
    setSvcRow(
      'net-row-baidu-badge','net-row-baidu-sub','net-go-baidu',
      bdOn?'on':(bdPaused?'paused':'off'),
      bdOn?('已启用云端识图（Key：'+String(nativeSettings.baiduApiKeyMasked||'****')+'）')
        :(bdPaused?('已填密钥（'+String(nativeSettings.baiduApiKeyMasked||'****')+'），但总开关已关闭'):'台区核表拍屏/表格高精度云端识别复核'),
      '去配置','管理'
    );
  }
  function openNetStatusModal(){
    if(ready)refreshNativeSettings();
    renderNetStatusModal();
    if($('net-status-modal'))$('net-status-modal').classList.remove('hidden');
  }
  function syncSettingsUI(){
    const scale=normalizeFontScale(state.fontScale);
    const skin=normalizeSkin(state.skin);
    state.fontScale=scale;
    state.skin=skin;
    const dark=state.theme==='dark';
    setPill('setting-theme',dark,'已开启','已关闭');
    setPill('setting-high-contrast',!!state.highContrast,'高对比(强光)','标准对比');
    setPill('setting-auto-collapse',state.autoCollapse,'已开启','固定顶部');
    setPill('setting-default-all',state.defaultAllFields,'全表搜索','仅核心字段');
    setPill('setting-dial-nudge',state.dialNudge,'已开启','已关闭');
    setPill('setting-survey-prefix',!!state.surveyStrictPrefix,'严格校验','已关闭');
    document.querySelectorAll('[data-skin-choice]').forEach(btn=>{
      const act=btn.dataset.skinChoice===skin;
      btn.classList.toggle('active',act);
      btn.setAttribute('aria-pressed',String(act));
    });
    const qTheme=$('quick-theme-btn'),qThemeVal=$('quick-theme-val');
    if(qTheme){qTheme.classList.toggle('active',dark);qTheme.setAttribute('aria-pressed',String(dark));}
    if(qThemeVal)qThemeVal.textContent=dark?'已开启':'当前浅色';
    const qCon=$('quick-contrast-btn'),qConVal=$('quick-contrast-val');
    if(qCon){qCon.classList.toggle('active',!!state.highContrast);qCon.setAttribute('aria-pressed',String(!!state.highContrast));}
    if(qConVal)qConVal.textContent=state.highContrast?'已开启':'标准对比';
    document.querySelectorAll('[data-font-choice]').forEach(btn=>{
      const act=btn.dataset.fontChoice===scale;
      btn.classList.toggle('active',act);
      btn.setAttribute('aria-pressed',String(act));
    });
    const beep=nativeSettings.scanBeepEnabled!==false;
    const sysScale=Number(nativeSettings.systemFontScale||1),sysNote=$('font-sys-note');
    if(sysNote){
      if(sysScale>=1.15){sysNote.textContent='检测到手机系统字体为 '+String(Number(sysScale.toFixed(2)))+'×，已防叠加撑爆排版，当前由上方档位精准控制。';sysNote.classList.remove('hidden')}
      else sysNote.classList.add('hidden');
    }
    setPill('setting-beep',beep,'已开启','已关闭');
    setPill('setting-vibrate',nativeSettings.scanVibrateEnabled!==false,'已开启','已关闭');
    setPill('setting-scan-tts',nativeSettings.scanTtsEnabled!==false,'已开启','已关闭');
    const ttsBox=$('tts-custom-box');if(ttsBox)ttsBox.classList.toggle('disabled',nativeSettings.scanTtsEnabled===false);
    const ttsFields=getTtsFieldSet(),ttsTailLen=getTtsTailLen();
    document.querySelectorAll('[data-tts-field]').forEach(btn=>{
      const act=ttsFields.has(btn.dataset.ttsField);
      btn.classList.toggle('active',act);
      btn.setAttribute('aria-pressed',String(act));
    });
    document.querySelectorAll('[data-tts-tail]').forEach(btn=>{
      const act=Number(btn.dataset.ttsTail)===ttsTailLen;
      btn.classList.toggle('active',act);
      btn.setAttribute('aria-pressed',String(act));
    });
    const ttsPreview=$('tts-preview-text');
    if(ttsPreview){
      const sample=buildScanTtsText({name:'示例住户01',asset:'0000000000000000010001',account:'000100000001',area:'示例东一变',boxRow:'1',boxColumn:'1'},{noteStatus:'issue'});
      ttsPreview.textContent='示例：'+(sample||'未选择');
    }
    setPill('setting-default-torch',!!nativeSettings.scanDefaultTorch,'自动开启','手动开关');
    const amapSt=$('amap-key-status');
    if(amapSt){
      amapSt.textContent=nativeSettings.amapKeySet
        ?('已保存高德 Key（'+String(nativeSettings.amapKeyMasked||'****')+'）· 地标水印与小地图已启用')
        :'未配置高德 Key · 当前使用本地坐标纠偏导航（按需填写可解锁中文地标与小地图）';
    }
    const amapInp=$('amap-key-input');
    if(amapInp&&document.activeElement!==amapInp){
      amapInp.value=String(nativeSettings.amapKey||'');
    }
    const bdBadge=$('baidu-ocr-badge'),bdSt=$('baidu-ocr-status');
    if(bdBadge||bdSt){
      const bdOn=!!nativeSettings.baiduOcrConfigured;
      const bdPaused=!bdOn&&!!nativeSettings.baiduOcrHasKeys;
      const mk=String(nativeSettings.baiduApiKeyMasked||'****');
      if(bdBadge){
        bdBadge.className='net-svc-badge '+(bdOn?'on':(bdPaused?'paused':'off'));
        bdBadge.textContent=bdOn?'在线':(bdPaused?'已停用':'未配置');
      }
      if(bdSt){
        bdSt.textContent=bdOn
          ?('已启用百度云高精度识图（Key：'+mk+'）· 与「台区核表」实时同步')
          :(bdPaused?('已填密钥（'+mk+'），但总开关已关闭 · 可前往台区核表重新启用'):'未配置 API Key / Secret Key（当前仅使用本机快速 OCR）');
      }
    }
    setPill('setting-closeup-zoom',!!nativeSettings.scanCloseupZoom,'默认 2×','默认 1×');
    setPill('setting-auto-update',nativeSettings.autoCheckUpdate!==false,'已开启','已关闭');
    setPill('setting-preserve-bg',nativeSettings.preserveOnBackground!==false,'保留现场','每次清回首页');
    setPill('setting-auto-scan-gps',nativeSettings.autoScanGps!==false,'已开启','已关闭');
    setPill('setting-webdav-auto',nativeSettings.webDavAutoSync!==false,'已开启','已关闭');
    const davSt=$('webdav-status');
    if(davSt){
      if(nativeSettings.webDavConfigured){
        const last=Number(nativeSettings.webDavLastSyncAt||0);
        const lastTxt=last>0?(' · 上次同步 '+new Date(last).toLocaleString('zh-CN',{hour12:false})):' · 尚未同步';
        const pendTxt=nativeSettings.webDavPendingUpload?' · 待有网补传':'';
        davSt.textContent='已配置：'+String(nativeSettings.webDavUser||'')+'（'+String(nativeSettings.webDavUrl||'')+'）'+lastTxt+pendTxt;
      }else{
        davSt.textContent='未配置同步 · 备注与坐标仅保存在本机';
      }
    }
    if($('webdav-url')&&!$('webdav-url').value&&nativeSettings.webDavUrl)$('webdav-url').value=nativeSettings.webDavUrl;
    if($('webdav-user')&&!$('webdav-user').value&&nativeSettings.webDavUser)$('webdav-user').value=nativeSettings.webDavUser;
    if($('webdav-author')&&document.activeElement!==$('webdav-author'))$('webdav-author').value=String(nativeSettings.webDavAuthor||'');
    const loud=nativeSettings.scanSoundLoud!==false;
    document.querySelectorAll('[data-sound-loud]').forEach(btn=>{
      const act=String(loud)===btn.dataset.soundLoud;
      btn.classList.toggle('active',act);
      btn.setAttribute('aria-pressed',String(act));
    });
    const stream=nativeSettings.scanAudioStream==='alarm'?'alarm':'media';
    document.querySelectorAll('[data-audio-stream]').forEach(btn=>{
      const act=btn.dataset.audioStream===stream;
      btn.classList.toggle('active',act);
      btn.setAttribute('aria-pressed',String(act));
    });
    const cd=Number(nativeSettings.batchCooldownMs||1800);
    document.querySelectorAll('[data-cooldown]').forEach(btn=>{
      const act=Number(btn.dataset.cooldown)===cd;
      btn.classList.toggle('active',act);
      btn.setAttribute('aria-pressed',String(act));
    });
    const muted=stream==='alarm'?!!nativeSettings.streamMuted:!!(nativeSettings.streamMuted||nativeSettings.mediaMuted);
    const warn=$('sound-muted-warn'),warnTxt=$('sound-muted-text'),switchAlarm=$('switch-alarm-stream');
    if(warn){
      warn.classList.toggle('hidden',!(beep&&muted));
      if(warnTxt)warnTxt.textContent=stream==='alarm'
        ?'检测到手机闹钟音量为 0%，请按手机侧面“音量+”调大闹钟音量后再试听。'
        :'检测到手机媒体音量为 0%，请按手机侧面“音量+”调大媒体音量，或一键切换下方“闹钟强提醒”。';
      if(switchAlarm)switchAlarm.classList.toggle('hidden',stream==='alarm');
    }
    renderNetStatusPill();
    if(typeof updateSettingsCategorySummaries==='function')updateSettingsCategorySummaries();
  }
  function applyAppearance(syncNative){
    const dark=state.theme==='dark';
    const scale=normalizeFontScale(state.fontScale);
    const skin=normalizeSkin(state.skin);
    state.fontScale=scale;
    state.skin=skin;
    if(window.TSUI&&typeof window.TSUI.applyTheme==='function'){
      window.TSUI.applyTheme({theme:dark?'dark':'light',highContrast:!!state.highContrast,fontScale:scale,skin});
    }else{
      document.documentElement.dataset.theme=dark?'dark':'light';
      document.documentElement.dataset.skin=skin;
      document.body.dataset.theme=dark?'dark':'light';
      document.body.dataset.skin=skin;
      $('app').dataset.theme=dark?'dark':'light';
      $('app').dataset.skin=skin;
      $('app').dataset.font=scale;
      $('app').dataset.contrast=state.highContrast?'high':'normal';
    }
    const meta=document.querySelector('meta[name="theme-color"]');
    if(meta){
      const bg=skin==='green'?(dark?'#0B1210':'#EFF5F3'):(skin==='iron'?(dark?'#090A0D':'#EFEFEF'):(dark?'#0C1117':'#F1F4F8'));
      meta.setAttribute('content',bg);
    }
    syncSettingsUI();
    if(syncNative)native('setAppearance',[dark]);
    try{if(window.Android&&typeof window.Android.syncUiAppearance==='function')window.Android.syncUiAppearance(dark,!!state.highContrast,scale);}catch(e){}
    try{if(window.Android&&typeof window.Android.syncUiSkin==='function')window.Android.syncUiSkin(skin);}catch(e){}
  }
  function setSkin(skin){
    const next=normalizeSkin(skin);
    if(state.skin===next){syncSettingsUI();return;}
    state.skin=next;
    applyAppearance(true);
    save();
    toast('已切换主题皮肤：'+SKINS[next]);
  }
  function toggleTheme(){state.theme=state.theme==='dark'?'light':'dark';applyAppearance(true);save();toast(state.theme==='dark'?'已开启夜间深色模式':'已切换为浅色模式')}
  function setFontScale(scale){
    const next=normalizeFontScale(scale);
    state.fontScaleUserSet=true;
    if(state.fontScale===next){save();return}
    state.fontScale=next;
    applyAppearance(false);
    save();
    toast('字体已调整为：'+FONT_SCALES[next]);
  }
  function refreshNativeSettings(){send('getNativeSettings',[])}
  function updateNativeSetting(patch){
    Object.assign(nativeSettings,patch||{});
    syncSettingsUI();
    send('saveNativeSettings',[JSON.stringify(patch||{})]);
  }
  function updateBackToTop(){
    const btn=$('back-to-top');
    if(!btn)return;
    const show=state.tab==='query'&&$('detail').classList.contains('hidden')&&currentRows.length>0&&$('results-scroll').scrollTop>320;
    btn.classList.toggle('hidden',!show);
  }
  function dial(value){const number=phoneNumber(value);if(!number){toast('这项号码暂不支持快速拨号');return}window.persistState();$('search-input').blur();native('dial',[number])}
  function date(value,short){if(!value)return '尚未导入';let d=new Date(typeof value==='number'&&value<1e12?value*1000:value);if(isNaN(d))return String(value);const n=new Date();if(short){if(d.toDateString()===n.toDateString())return d.toLocaleTimeString('zh-CN',{hour:'2-digit',minute:'2-digit'});return (d.getMonth()+1)+'月'+d.getDate()+'日'}return d.getFullYear()+'年'+(d.getMonth()+1)+'月'+d.getDate()+'日 '+String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0')}
  function native(method,args){if(window.Android&&typeof window.Android[method]==='function'){try{window.Android[method].apply(window.Android,args||[]);return true}catch(e){toast('操作未完成，请重试');return false}}if(window.DEV_DATA){dev(method,args||[]);return true}if(method==='loadState'||method==='getStats'){setTimeout(()=>window.NativeResult({id:args[args.length-1],type:method==='loadState'?'state':'stats',error:'请在安装后的安卓 App 内打开数据库'}),0);return true}if(method!=='saveState')toast('请在安装后的安卓 App 内使用此功能');return false}
  function send(method,args,meta){const id=String(++requestSequence);requests[id]=Object.assign({generation,databaseId:state.databaseId},meta||{});if(!native(method,(args||[]).concat(id))){setTimeout(()=>window.NativeResult({id,type:({getStats:'stats',getDatabases:'databases',getDiagnostics:'diagnostics',migrateNotes:'notesMigrated',getHistory:'history',getDetail:'detail',searchAdvanced:'search',countAdvanced:'advCount',suggestFieldValues:'suggest',searchBatchScan:'batchScan',saveRecordNote:'noteSaved',saveRecordNoteWithStatus:'noteSaved',renameDatabase:'renameDatabase',loadFilterPresets:'presets',saveFilterPresets:'presets',loadState:'state',getNativeSettings:'nativeSettings',saveNativeSettings:'nativeSettings',resetNativeSettings:'nativeSettings',testScanSound:'soundTested',clearImportCache:'cacheCleared',getPermissionsStatus:'permissionsStatus',requestAllMissingPermissions:'permissionsStatus',updateRecordField:'recordFieldUpdated',updateRecordBoxPosition:'recordFieldUpdated',revertRecordField:'recordFieldUpdated',saveBoxProfile:'boxProfileSaved',getBoxSharedSummary:'boxSharedSummary',deleteBoxPhoto:'boxPhotoDeleted',recordLiveScanFootprint:'scanFootprintRecorded',saveCustomTagsSync:'customTagsSaved',loadCustomTagsSync:'customTagsLoaded'})[method]||method,error:'操作未完成，请重试'}),0)}return id}
  function busy(){return importing||switching}
  function updateCompactSummary(){
    let title,count;
    if(resultContext.matchType==='box'&&resultContext.boxAsset&&total>0){
      title='箱内电表';
      count=more?'已载入 '+currentRows.length.toLocaleString('zh-CN')+' / '+total.toLocaleString('zh-CN')+' 块':'共 '+total.toLocaleString('zh-CN')+' 块';
    }else if(resultContext.matchType==='batch'){
      title='连续扫码';
      count='匹配 '+total.toLocaleString('zh-CN')+' 条';
    }else{
      title=($('results-title').textContent||'').trim()||'全部用户';
      count=($('results-count').textContent||'').trim()||'共 0 条';
    }
    $('compact-title').textContent=title;
    $('compact-count').textContent=count;
    $('compact-search').setAttribute('aria-label','展开搜索：'+title+'，'+count);
  }
  const ADVANCED_OPS={contains:'包含',notContains:'不包含',equals:'等于',notEquals:'不等于',empty:'为空',notEmpty:'不为空'};
  const QUICK_FIELDS=['台区编号','台区','地址','用户分类'];
  function fieldByIndex(index){return (state.fields||[]).find(f=>Number(f.index)===Number(index))||null}
  function fieldIndexByLabel(label){const f=(state.fields||[]).find(x=>x.label===label);return f?Number(f.index):-1}
  function orderedFields(){
    const fields=state.fields||[],priority=new Map(),common=[],rest=[];
    QUICK_FIELDS.forEach((label,i)=>priority.set(label,i));
    fields.forEach(f=>{if(priority.has(f.label))common.push(f);else rest.push(f)});
    common.sort((a,b)=>priority.get(a.label)-priority.get(b.label));
    return common.concat(rest);
  }
  function fieldOptions(selected){
    return orderedFields().map(f=>'<option value="'+esc(f.index)+'"'+(String(f.index)===String(selected)?' selected':'')+'>'+esc(f.label)+'</option>').join('');
  }
  function operatorOptions(selected){return Object.keys(ADVANCED_OPS).map(key=>'<option value="'+key+'"'+(key===selected?' selected':'')+'>'+ADVANCED_OPS[key]+'</option>').join('')}
  function normalizeCond(c){
    if(!c||!fieldByIndex(c.i))return null;
    const op=ADVANCED_OPS[c.op]?c.op:'contains';
    if(op==='empty'||op==='notEmpty')return {i:Number(c.i),op,v:'',vs:[]};
    const vs=Array.isArray(c.vs)?c.vs.map(x=>String(x||'').trim()).filter((x,i,a)=>x&&a.indexOf(x)===i):[];
    if(vs.length)return {i:Number(c.i),op,v:'',vs};
    const v=String(c.v||'').trim();
    if(!v)return null;
    return {i:Number(c.i),op,v};
  }
  function conditionValues(c){
    if(Array.isArray(c&&c.vs)&&c.vs.length){
      return c.vs.map(x=>String(x||'').trim()).filter((x,i,a)=>x&&a.indexOf(x)===i);
    }
    const v=String(c&&c.v||'').trim();
    return v?[v]:[];
  }
  function normalizedConditions(){return (state.advanced.conditions||[]).map(normalizeCond).filter(Boolean)}
  function effectiveAdvancedConditions(fromModal){
    const list=normalizedConditions();
    const a=state.advanced||emptyAdvanced();
    const onlyNoted=fromModal?$('advanced-only-noted').checked:!!a.onlyNoted;
    const missingPhone=fromModal?$('advanced-missing-phone').checked:!!a.missingPhone;
    const statusOk=fromModal?($('advanced-status-ok')&&$('advanced-status-ok').checked):!!a.statusOk;
    const statusIssue=fromModal?($('advanced-status-issue')&&$('advanced-status-issue').checked):!!a.statusIssue;
    const statusReplace=fromModal?($('advanced-status-replace')&&$('advanced-status-replace').checked):!!a.statusReplace;
    const statusFault=fromModal?($('advanced-status-fault')&&$('advanced-status-fault').checked):!!a.statusFault;
    const statusUnreachable=fromModal?($('advanced-status-unreachable')&&$('advanced-status-unreachable').checked):!!a.statusUnreachable;
    const tagFilter=String(a.tagFilter||'').trim();
    const missingBoxPos=!!a.missingBoxPos;
    if(onlyNoted)list.push({i:-2,op:'hasNote'});
    if(missingPhone)list.push({i:-3,op:'missingPhone'});
    if(missingBoxPos)list.push({i:-4,op:'missingBoxPos'});
    if(statusOk)list.push({i:-5,op:'statusOk'});
    if(statusIssue)list.push({i:-6,op:'statusIssue'});
    if(statusReplace)list.push({i:-7,op:'statusReplace'});
    if(statusFault)list.push({i:-8,op:'statusFault'});
    if(statusUnreachable)list.push({i:-9,op:'statusUnreachable'});
    if(tagFilter)list.push({i:-10,op:'tag',v:tagFilter});
    return list;
  }
  function advancedActive(){
    const a=state.advanced||emptyAdvanced();
    return normalizedConditions().length>0||!!a.allFields||!!a.onlyNoted||!!a.missingPhone||!!a.missingBoxPos||!!a.statusOk||!!a.statusIssue||!!a.statusReplace||!!a.statusFault||!!a.statusUnreachable||!!a.tagFilter;
  }
  function advancedKey(){
    const a=state.advanced||emptyAdvanced();
    return JSON.stringify({conditions:normalizedConditions(),allFields:!!a.allFields,onlyNoted:!!a.onlyNoted,missingPhone:!!a.missingPhone,missingBoxPos:!!a.missingBoxPos,statusOk:!!a.statusOk,statusIssue:!!a.statusIssue,tagFilter:String(a.tagFilter||'')});
  }
  function advancedText(){
    const a=state.advanced||emptyAdvanced(),parts=[];
    normalizedConditions().forEach(c=>{
      const label=fieldByIndex(c.i)?fieldByIndex(c.i).label:'未知字段';
      const op=ADVANCED_OPS[c.op]||c.op;
      const vals=conditionValues(c);
      parts.push(label+' '+op+(vals.length?' '+vals.join(' / '):''));
    });
    if(a.onlyNoted)parts.push('仅看有本地备注');
    if(a.missingPhone)parts.push('缺手机号');
    if(a.missingBoxPos)parts.push('缺箱内行列');
    if(a.statusOk)parts.push('仅看已核实');
    if(a.statusIssue)parts.push('全部异常');
    if(a.statusReplace)parts.push('待换表');
    if(a.statusFault)parts.push('表计故障');
    if(a.statusUnreachable)parts.push('用户失联');
    if(a.tagFilter&&CAT_META[a.tagFilter])parts.push(CAT_META[a.tagFilter].label);
    if(a.allFields)parts.push(parts.length?'全字段搜索':'已开启全字段搜索');
    return parts.join(' · ');
  }
  function renderAdvancedQuick(){
    const host=$('advanced-quick');
    if(!host)return;
    host.innerHTML=QUICK_FIELDS.map(label=>{const index=fieldIndexByLabel(label);return index<0?'':'<button type="button" data-quick-index="'+index+'">'+esc(label)+'</button>'}).join('');
    host.querySelectorAll('[data-quick-index]').forEach(button=>button.onclick=()=>addCondition(Number(button.dataset.quickIndex)));
  }
  function renderFilterPresets(){
    const host=$('advanced-presets');
    if(!host)return;
    const items=(Array.isArray(filterPresets)?filterPresets:[]).map((p,idx)=>
      '<span class="preset-item"><button type="button" class="preset-apply" data-preset-apply="'+idx+'">'+esc(p.name||'方案 '+(idx+1))+'</button><button type="button" class="preset-del" data-preset-del="'+idx+'" aria-label="删除方案 '+esc(p.name||'')+'">×</button></span>'
    ).join('');
    const canSave=effectiveAdvancedConditions(true).length>0;
    const saveBtn=canSave?'<button type="button" class="preset-save-btn" id="advanced-save-preset">+ 保存当前方案</button>':'';
    if(!items&&!saveBtn){host.innerHTML='<span class="advanced-presets-label">常用方案：配置条件后可保存为快捷方案</span>';return;}
    host.innerHTML='<span class="advanced-presets-label">常用方案：</span>'+items+saveBtn;
    host.querySelectorAll('[data-preset-apply]').forEach(btn=>btn.onclick=()=>{
      const preset=filterPresets[Number(btn.dataset.presetApply)];
      if(!preset)return;
      hideAdvancedSuggest();
      const restored=(Array.isArray(preset.conditions)?preset.conditions:[]).map(c=>({i:Number(c.i),op:c.op||'contains',v:String(c.v||''),vs:Array.isArray(c.vs)?c.vs.slice():[]})).filter(c=>fieldByIndex(c.i));
      state.advanced={conditions:restored,allFields:!!preset.allFields,onlyNoted:!!preset.onlyNoted,missingPhone:!!preset.missingPhone,missingBoxPos:!!preset.missingBoxPos};
      $('advanced-all-fields').checked=!!state.advanced.allFields;
      $('advanced-only-noted').checked=!!state.advanced.onlyNoted;
      $('advanced-missing-phone').checked=!!state.advanced.missingPhone;
      renderAdvancedConditions();
      requestAdvancedCount(true);
      toast('已套用方案：'+(preset.name||'筛选方案'));
    });
    host.querySelectorAll('[data-preset-del]').forEach(btn=>btn.onclick=()=>{
      const idx=Number(btn.dataset.presetDel);
      filterPresets.splice(idx,1);
      renderFilterPresets();
      if(ready&&state.databaseId)latestPresets=send('saveFilterPresets',[state.databaseId,JSON.stringify(filterPresets)]);
    });
    const saveEl=$('advanced-save-preset');
    if(saveEl)saveEl.onclick=()=>{
      const conds=normalizedConditions(),onlyNoted=!!$('advanced-only-noted').checked,missingPhone=!!$('advanced-missing-phone').checked;
      if(!conds.length&&!onlyNoted&&!missingPhone)return;
      const firstLabel=conds.length?((fieldByIndex(conds[0].i)||{}).label||'筛选'):(onlyNoted?'本地备注':'缺手机号');
      const firstVal=conds.length?(conditionValues(conds[0])[0]||''):'';
      const defName=(firstLabel+(firstVal?'-'+firstVal:'')).slice(0,24);
      openInputModal({title:'保存为常用筛选方案',desc:'下次打开高级筛选可一键套用',value:defName,placeholder:'输入方案名称'},name=>{
        filterPresets.unshift({name,conditions:conds,allFields:!!$('advanced-all-fields').checked,onlyNoted,missingPhone});
        if(filterPresets.length>20)filterPresets=filterPresets.slice(0,20);
        renderFilterPresets();
        if(ready&&state.databaseId)latestPresets=send('saveFilterPresets',[state.databaseId,JSON.stringify(filterPresets)]);
        toast('已保存方案：'+name);
      });
    };
  }
  function refreshFilterPresets(){
    if(!ready||!state.databaseId){filterPresets=[];renderFilterPresets();return;}
    latestPresets=send('loadFilterPresets',[state.databaseId]);
  }
  function updateAdvancedCountLabel(){
    const btn=$('advanced-apply-btn');
    if(!btn)return;
    if(advPreviewTotal===null)btn.textContent='应用中…';
    else btn.textContent='应用 ('+Number(advPreviewTotal||0).toLocaleString('zh-CN')+')';
  }
  function requestAdvancedCount(immediate){
    clearTimeout(countTimer);
    if($('advanced-modal').classList.contains('hidden'))return;
    const conds=effectiveAdvancedConditions(true),allF=!!$('advanced-all-fields').checked;
    if(!conds.length&&!allF&&!state.query.trim()){
      advPreviewTotal=Number(stats.count||0);
      updateAdvancedCountLabel();
      return;
    }
    const run=()=>{
      if(!ready||!state.databaseId||$('advanced-modal').classList.contains('hidden'))return;
      latestAdvCount=send('countAdvanced',[state.query.trim(),state.mode,JSON.stringify(effectiveAdvancedConditions(true)),!!$('advanced-all-fields').checked,state.databaseId]);
    };
    if(immediate)run();else countTimer=setTimeout(run,90);
  }
  function highlightTerm(value,term){
    const text=String(value==null?'':value),q=String(term==null?'':term).trim();
    if(!q)return esc(text);
    const lower=text.toLocaleLowerCase(),needle=q.toLocaleLowerCase();
    let out='',pos=0,hit;
    while((hit=lower.indexOf(needle,pos))>=0){
      out+=esc(text.slice(pos,hit))+'<mark class="highlight">'+esc(text.slice(hit,hit+q.length))+'</mark>';
      pos=hit+q.length;
    }
    return out+esc(text.slice(pos));
  }
  function hideAdvancedSuggest(){
    clearTimeout(suggestTimer);
    clearTimeout(suggestBlurTimer);
    latestSuggest='';
    activeSuggest=null;
    document.querySelectorAll('[data-cond-suggest]').forEach(el=>{el.classList.add('hidden');el.innerHTML=''});
  }
  function renderAdvancedSuggest(){
    document.querySelectorAll('[data-cond-suggest]').forEach(el=>{
      const pos=Number(el.dataset.condSuggest);
      if(!activeSuggest||activeSuggest.position!==pos||$('advanced-modal').classList.contains('hidden')){
        el.classList.add('hidden');el.innerHTML='';return;
      }
      const cond=(state.advanced.conditions||[])[pos];
      if(!cond||cond.op==='empty'||cond.op==='notEmpty'){el.classList.add('hidden');el.innerHTML='';return;}
      const fieldObj=fieldByIndex(activeSuggest.fieldIndex);
      const fieldLabel=fieldObj?fieldObj.label:'该字段';
      const q=String(activeSuggest.query||'').trim();
      const items=activeSuggest.items||[];
      const totalMatches=Number(activeSuggest.totalMatches||items.length);
      const multi=!!suggestMultiMode[pos];
      const existingChips=Array.isArray(cond.vs)?cond.vs:[];
      let html='';
      if(activeSuggest.loading&&!items.length){
        html='<div class="advanced-suggest-empty">正在查找“'+esc(fieldLabel)+'”可筛选内容…</div>';
      }else if(!items.length){
        html='<div class="advanced-suggest-empty">'+(q?'“'+esc(fieldLabel)+'”中暂未找到包含“'+esc(q)+'”的项目':'当前数据库“'+esc(fieldLabel)+'”暂无可筛选内容')+'</div>';
      }else{
        const headText=q
          ?(totalMatches>items.length?'匹配“'+q+'”共 '+totalMatches+' 项，显示前 '+items.length+' 项':'匹配“'+q+'”的'+fieldLabel+'（'+totalMatches+' 项）')
          :(totalMatches>items.length?'常用'+fieldLabel+'（前 '+items.length+' / '+totalMatches+' 项）':'可选'+fieldLabel+'（共 '+totalMatches+' 项）');
        html='<div class="advanced-suggest-head"><span>'+esc(headText)+'</span><button type="button" class="suggest-multi-toggle'+(multi?' active':'')+'" data-suggest-multi="'+pos+'">'+(multi?'多选已开（完成）':'+ 多选')+'</button></div>'+
          '<div class="advanced-suggest-list">'+items.map((item,idx)=>{
            const active=idx===activeSuggest.activeIndex,inChips=existingChips.includes(item.value);
            return '<div class="advanced-suggest-item-wrap"><button type="button" class="advanced-suggest-item'+(active?' active':'')+(inChips?' in-chips':'')+'" role="option" aria-selected="'+String(active||inChips)+'" data-suggest-pos="'+pos+'" data-suggest-index="'+idx+'">'+
              '<span class="advanced-suggest-val">'+(inChips?'✓ ':'')+highlightTerm(item.value,q)+'</span>'+
              '<span class="advanced-suggest-count">'+Number(item.count||0).toLocaleString('zh-CN')+' 条</span></button>'+
              '<button type="button" class="suggest-add-chip" data-suggest-add-pos="'+pos+'" data-suggest-add-idx="'+idx+'" aria-label="添加到多选">+</button></div>';
          }).join('')+'</div>';
      }
      el.innerHTML=html;
      el.classList.remove('hidden');
    });
  }
  function addConditionChip(position,value){
    const condition=(state.advanced.conditions||[])[position];
    if(!condition)return;
    const val=String(value==null?'':value).trim();
    if(!val)return;
    if(!Array.isArray(condition.vs))condition.vs=[];
    const idx=condition.vs.indexOf(val);
    if(idx>=0)condition.vs.splice(idx,1);
    else{
      const curSingle=String(condition.v||'').trim();
      if(curSingle&&curSingle!==val&&!condition.vs.includes(curSingle)&&!(activeSuggest&&curSingle===activeSuggest.query)){
        condition.vs.push(curSingle);
      }
      condition.vs.push(val);
    }
    renderAdvancedConditions();
    renderFilterPresets();
    requestAdvancedCount(true);
    const input=$('advanced-conditions').querySelector('[data-cond-value="'+position+'"]');
    if(input&&suggestMultiMode[position]){
      const q=activeSuggest?activeSuggest.query:input.value;
      suppressSuggestFocusOnce=true;
      input.focus();
      requestAdvancedSuggest(position,condition.i,q,true);
    }
  }
  function applyAdvancedSuggestion(position,value){
    const condition=(state.advanced.conditions||[])[position];
    if(!condition)return;
    if(suggestMultiMode[position]){addConditionChip(position,value);return;}
    condition.v=String(value==null?'':value);
    const input=$('advanced-conditions').querySelector('[data-cond-value="'+position+'"]');
    if(input){input.value=condition.v;input.blur();}
    hideAdvancedSuggest();
    renderFilterPresets();
    requestAdvancedCount(true);
  }
  function requestAdvancedSuggest(position,fieldIndex,rawQuery,immediate){
    const condition=(state.advanced.conditions||[])[position];
    if(!condition||condition.op==='empty'||condition.op==='notEmpty'||!ready||!state.databaseId){hideAdvancedSuggest();return;}
    const query=String(rawQuery==null?'':rawQuery).trim();
    const limit=query?30:20;
    const prevItems=activeSuggest&&activeSuggest.position===position&&activeSuggest.fieldIndex===Number(fieldIndex)?activeSuggest.items:[];
    activeSuggest={position,fieldIndex:Number(fieldIndex),query,items:prevItems,totalMatches:prevItems.length,loading:true,activeIndex:-1};
    if(!prevItems.length)renderAdvancedSuggest();
    clearTimeout(suggestTimer);
    const run=()=>{
      if($('advanced-modal').classList.contains('hidden'))return;
      const cur=(state.advanced.conditions||[])[position];
      if(!cur||Number(cur.i)!==Number(fieldIndex)||cur.op==='empty'||cur.op==='notEmpty')return;
      latestSuggest=send('suggestFieldValues',[Number(fieldIndex),query,limit,state.databaseId],{position,fieldIndex:Number(fieldIndex),query});
    };
    if(immediate)run();else suggestTimer=setTimeout(run,70);
  }
  function renderAdvancedConditions(){
    const host=$('advanced-conditions'),conditions=state.advanced.conditions||[];
    host.innerHTML=conditions.map((c,position)=>{
      const label=fieldByIndex(c.i)?fieldByIndex(c.i).label:'';
      const valueHidden=c.op==='empty'||c.op==='notEmpty';
      const chips=Array.isArray(c.vs)?c.vs:[];
      const chipsHtml=(!valueHidden&&chips.length)?'<div class="advanced-chips">'+chips.map((v,ci)=>'<span class="advanced-chip"><span>'+esc(v)+'</span><button type="button" data-chip-pos="'+position+'" data-chip-idx="'+ci+'" aria-label="移除 '+esc(v)+'">×</button></span>').join('')+'</div>':'';
      return '<div class="advanced-condition'+(valueHidden?' value-hidden':'')+'" data-condition="'+position+'">'+
        '<div class="advanced-condition-row"><select class="advanced-field-select" data-cond-field="'+position+'" aria-label="筛选字段">'+fieldOptions(c.i)+'</select>'+
        '<select class="advanced-op-select" data-cond-op="'+position+'" aria-label="匹配方式">'+operatorOptions(c.op)+'</select>'+
        '<button type="button" class="advanced-remove" data-cond-remove="'+position+'" aria-label="删除条件 '+esc(label)+'"><svg aria-hidden="true"><use href="#i-close"/></svg></button></div>'+
        '<input class="advanced-value" data-cond-value="'+position+'" type="text" value="'+esc(c.v||'')+'" placeholder="'+(chips.length?'继续输入筛选其他'+esc(label||'值'):'输入关键词或单字，自动列出'+esc(label||'匹配项'))+'" autocomplete="off" spellcheck="false" aria-label="筛选值">'+
        chipsHtml+
        '<div class="advanced-suggest hidden" data-cond-suggest="'+position+'" role="listbox" aria-label="匹配筛选内容"></div>'+
      '</div>';
    }).join('');
    $('advanced-empty').classList.toggle('hidden',conditions.length>0);
    host.querySelectorAll('[data-cond-field]').forEach(select=>select.onchange=()=>{
      const position=Number(select.dataset.condField),condition=state.advanced.conditions[position];
      if(condition){condition.i=Number(select.value);condition.vs=[];}
      hideAdvancedSuggest();
      renderAdvancedConditions();
      renderFilterPresets();
      requestAdvancedCount(true);
    });
    host.querySelectorAll('[data-cond-op]').forEach(select=>select.onchange=()=>{
      const position=Number(select.dataset.condOp),condition=state.advanced.conditions[position];
      if(!condition)return;
      condition.op=select.value;
      if(condition.op==='empty'||condition.op==='notEmpty'){condition.v='';condition.vs=[];}
      hideAdvancedSuggest();
      renderAdvancedConditions();
      renderFilterPresets();
      requestAdvancedCount(true);
    });
    host.querySelectorAll('[data-chip-pos]').forEach(btn=>btn.onclick=()=>{
      const pos=Number(btn.dataset.chipPos),idx=Number(btn.dataset.chipIdx),cond=state.advanced.conditions[pos];
      if(cond&&Array.isArray(cond.vs)){cond.vs.splice(idx,1);renderAdvancedConditions();renderFilterPresets();requestAdvancedCount(true);}
    });
    host.querySelectorAll('[data-cond-value]').forEach(input=>{
      const pos=Number(input.dataset.condValue);
      input.onfocus=()=>{
        clearTimeout(suggestBlurTimer);
        if(suppressSuggestFocusOnce){suppressSuggestFocusOnce=false;return;}
        const condition=state.advanced.conditions[pos];
        if(!condition||condition.op==='empty'||condition.op==='notEmpty')return;
        requestAdvancedSuggest(pos,condition.i,input.value,true);
        const card=input.closest('.advanced-condition');
        if(card)setTimeout(()=>{try{card.scrollIntoView({block:'nearest',behavior:'smooth'})}catch(e){}},200);
      };
      input.onclick=()=>{
        const condition=state.advanced.conditions[pos];
        if(!condition||condition.op==='empty'||condition.op==='notEmpty')return;
        if(!activeSuggest||activeSuggest.position!==pos)requestAdvancedSuggest(pos,condition.i,input.value,true);
      };
      input.oninput=()=>{
        const condition=state.advanced.conditions[pos];
        if(!condition)return;
        condition.v=input.value;
        requestAdvancedSuggest(pos,condition.i,input.value,false);
        renderFilterPresets();
        requestAdvancedCount(false);
      };
      input.onkeydown=e=>{
        if(!activeSuggest||activeSuggest.position!==pos||!activeSuggest.items.length)return;
        if(e.key==='ArrowDown'){
          e.preventDefault();
          activeSuggest.activeIndex=(activeSuggest.activeIndex+1)%activeSuggest.items.length;
          renderAdvancedSuggest();
        }else if(e.key==='ArrowUp'){
          e.preventDefault();
          activeSuggest.activeIndex=activeSuggest.activeIndex<=0?activeSuggest.items.length-1:activeSuggest.activeIndex-1;
          renderAdvancedSuggest();
        }else if(e.key==='Enter'&&activeSuggest.activeIndex>=0){
          e.preventDefault();
          const chosen=activeSuggest.items[activeSuggest.activeIndex];
          if(chosen)applyAdvancedSuggestion(pos,chosen.value);
        }else if(e.key==='Escape'){
          e.stopPropagation();
          hideAdvancedSuggest();
        }
      };
      input.onblur=()=>{
        clearTimeout(suggestBlurTimer);
        suggestBlurTimer=setTimeout(()=>{
          if(!activeSuggest||activeSuggest.position!==pos)return;
          const active=document.activeElement;
          const box=host.querySelector('[data-cond-suggest="'+pos+'"]');
          if(box&&active&&box.contains(active))return;
          const cond=state.advanced.conditions[pos];
          if(cond&&Array.isArray(cond.vs)&&cond.vs.length&&cond.v===activeSuggest.query){cond.v='';input.value='';}
          hideAdvancedSuggest();
        },160);
      };
    });
    host.querySelectorAll('[data-cond-suggest]').forEach(box=>{
      box.addEventListener('mousedown',e=>e.preventDefault());
      box.addEventListener('touchstart',()=>{suggestTouchMoved=false;clearTimeout(suggestBlurTimer)},{passive:true});
      box.addEventListener('touchmove',()=>{suggestTouchMoved=true},{passive:true});
      box.addEventListener('click',e=>{
        if(suggestTouchMoved){suggestTouchMoved=false;return;}
        const multiBtn=e.target.closest('[data-suggest-multi]');
        if(multiBtn){
          const p=Number(multiBtn.dataset.suggestMulti);
          suggestMultiMode[p]=!suggestMultiMode[p];
          if(!suggestMultiMode[p]){
            const cond=state.advanced.conditions[p];
            if(cond&&Array.isArray(cond.vs)&&cond.vs.length&&activeSuggest&&cond.v===activeSuggest.query)cond.v='';
            renderAdvancedConditions();
            hideAdvancedSuggest();
          }else renderAdvancedSuggest();
          return;
        }
        const addBtn=e.target.closest('[data-suggest-add-pos]');
        if(addBtn){
          const p=Number(addBtn.dataset.suggestAddPos),i=Number(addBtn.dataset.suggestAddIdx);
          if(activeSuggest&&activeSuggest.position===p&&activeSuggest.items[i]){
            suggestMultiMode[p]=true;
            addConditionChip(p,activeSuggest.items[i].value);
          }
          return;
        }
        const btn=e.target.closest('[data-suggest-index]');
        if(!btn)return;
        const pos=Number(btn.dataset.suggestPos),idx=Number(btn.dataset.suggestIndex);
        if(activeSuggest&&activeSuggest.position===pos&&activeSuggest.items[idx]){
          applyAdvancedSuggestion(pos,activeSuggest.items[idx].value);
        }
      });
    });
    host.querySelectorAll('[data-cond-remove]').forEach(button=>button.onclick=()=>removeCondition(Number(button.dataset.condRemove)));
    renderAdvancedSuggest();
  }
  function addCondition(index){
    if(!state.fields.length){toast('当前数据库没有可筛选字段');return}
    let chosen=Number.isFinite(Number(index))?Number(index):-1;
    if(!fieldByIndex(chosen)){
      const first=QUICK_FIELDS.map(fieldIndexByLabel).find(i=>i>=0);
      chosen=first>=0?first:Number(state.fields[0].index);
    }
    hideAdvancedSuggest();
    state.advanced.conditions.push({i:chosen,op:'contains',v:'',vs:[]});
    renderAdvancedConditions();
    renderFilterPresets();
    requestAdvancedCount(true);
    const rows=$('advanced-conditions').querySelectorAll('.advanced-condition');
    const last=rows[rows.length-1];
    if(last){const input=last.querySelector('.advanced-value');if(input)input.focus()}
  }
  function removeCondition(position){
    hideAdvancedSuggest();
    state.advanced.conditions.splice(position,1);
    suggestMultiMode={};
    renderAdvancedConditions();
    renderFilterPresets();
    requestAdvancedCount(true);
  }
  function updateAdvancedUI(){
    const eff=effectiveAdvancedConditions(false),a=state.advanced||emptyAdvanced(),active=eff.length>0||!!a.allFields;
    $('advanced-toggle').classList.toggle('active',active);
    $('advanced-toggle').disabled=!ready||!state.databaseId||!state.fields.length;
    $('advanced-badge').textContent=eff.length>0?String(eff.length):'全';
    $('advanced-badge').classList.toggle('hidden',!active);
    $('advanced-summary').classList.toggle('hidden',!active);
    if(active)$('advanced-summary-text').textContent=advancedText();
    $('advanced-toggle').setAttribute('aria-expanded',String(!$('advanced-modal').classList.contains('hidden')));
    $('advanced-subtitle').textContent=state.fields.length?'从当前数据库的 '+state.fields.length+' 列添加条件，多个条件同时满足':'当前数据库没有可筛选字段';
    $('advanced-add').disabled=!state.fields.length;
    $('search-input').placeholder=eff.length>0?'在筛选结果中搜索'+(total>0?'（'+total.toLocaleString('zh-CN')+' 条）':''):(a.allFields||state.defaultAllFields)?'搜索全部字段（姓名/电话/台区/线路/备注…）':DEFAULT_SEARCH_PLACEHOLDER;
  }
  function openAdvanced(){
    if(!ready||busy())return;
    if(!state.fields.length){toast('当前数据库没有可筛选字段');return}
    hideAdvancedSuggest();
    suggestMultiMode={};
    $('advanced-all-fields').checked=!!state.advanced.allFields;
    $('advanced-only-noted').checked=!!state.advanced.onlyNoted;
    $('advanced-missing-phone').checked=!!state.advanced.missingPhone;
    if($('advanced-status-ok'))$('advanced-status-ok').checked=!!state.advanced.statusOk;
    if($('advanced-status-issue'))$('advanced-status-issue').checked=!!state.advanced.statusIssue;
    if($('advanced-status-replace'))$('advanced-status-replace').checked=!!state.advanced.statusReplace;
    if($('advanced-status-fault'))$('advanced-status-fault').checked=!!state.advanced.statusFault;
    if($('advanced-status-unreachable'))$('advanced-status-unreachable').checked=!!state.advanced.statusUnreachable;
    document.querySelectorAll('[data-adv-tag]').forEach(btn=>{
      const act=String(state.advanced.tagFilter||'')===btn.dataset.advTag;
      btn.classList.toggle('active',act);
      btn.onclick=()=>{
        const next=(state.advanced.tagFilter===btn.dataset.advTag)?'':btn.dataset.advTag;
        state.advanced.tagFilter=next;
        document.querySelectorAll('[data-adv-tag]').forEach(b=>b.classList.toggle('active',b.dataset.advTag===next));
        requestAdvancedCount(true);
      };
    });
    renderFilterPresets();
    renderAdvancedQuick();
    renderAdvancedConditions();
    $('search-input').blur();
    $('advanced-modal').classList.remove('hidden');
    updateAdvancedUI();
    refreshFilterPresets();
    requestAdvancedCount(true);
    setTimeout(()=>{
      if($('advanced-modal').classList.contains('hidden'))return;
      const input=$('advanced-conditions').querySelector('.advanced-condition:not(.value-hidden) .advanced-value');
      if(input){
        if(String(input.value||'').trim())suppressSuggestFocusOnce=true;
        input.focus();
      }else $('advanced-add').focus();
    },80);
  }
  function closeAdvanced(returnFocus){
    clearTimeout(countTimer);
    hideAdvancedSuggest();
    $('advanced-modal').classList.add('hidden');
    updateAdvancedUI();
    if(returnFocus)$('advanced-toggle').focus();
  }
  function resetAdvancedState(){
    hideAdvancedSuggest();
    suggestMultiMode={};
    state.advanced=emptyAdvanced();
    updateAdvancedUI();
  }
  function applyAdvanced(){
    hideAdvancedSuggest();
    const conditions=normalizedConditions();
    state.advanced={conditions:conditions,allFields:!!$('advanced-all-fields').checked,onlyNoted:!!$('advanced-only-noted').checked,missingPhone:!!$('advanced-missing-phone').checked,missingBoxPos:!!(state.advanced&&state.advanced.missingBoxPos),statusOk:!!($('advanced-status-ok')&&$('advanced-status-ok').checked),statusIssue:!!($('advanced-status-issue')&&$('advanced-status-issue').checked),statusReplace:!!($('advanced-status-replace')&&$('advanced-status-replace').checked),statusFault:!!($('advanced-status-fault')&&$('advanced-status-fault').checked),statusUnreachable:!!($('advanced-status-unreachable')&&$('advanced-status-unreachable').checked),tagFilter:String(state.advanced&&state.advanced.tagFilter||'')};
    closeAdvanced(false);
    updateAdvancedUI();
    queueSearch();
  }
  function clearAdvanced(){
    resetAdvancedState();
    $('advanced-all-fields').checked=false;
    $('advanced-only-noted').checked=false;
    $('advanced-missing-phone').checked=false;
    closeAdvanced(false);
    queueSearch();
  }
  function canCollapseHomeChrome(){
    if(!state.autoCollapse||homeChromeCollapsed||!ready||busy()||state.tab!=='query')return false;
    if(!$('detail').classList.contains('hidden')||!$('qr-overlay').classList.contains('hidden'))return false;
    if(!state.databaseId||!currentRows.length)return false;
    const scroller=$('results-scroll');
    if(scroller.scrollTop<28)return false;
    return scroller.scrollHeight-scroller.clientHeight>=48;
  }
  function setHomeChromeCollapsed(collapsed,immediate){
    collapsed=!!collapsed;
    if(collapsed&&!canCollapseHomeChrome())return false;
    if(!immediate&&homeChromeCollapsed===collapsed)return true;
    if(immediate&&homeChromeCollapsed===collapsed&&!chromeAnimating)return true;
    const app=$('app'),topWrap=$('topbar-wrap'),queryChrome=$('query-chrome'),compactBar=$('compact-bar'),compactInner=compactBar.querySelector('.compact-bar-inner');
    const reduced=window.matchMedia&&window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    clearTimeout(chromeAnimTimer);
    const token=++chromeAnimToken;
    homeChromeCollapsed=collapsed;
    if(collapsed){
      const active=document.activeElement;
      if(active&&$('search-panel').contains(active)&&typeof active.blur==='function')active.blur();
      updateCompactSummary();
    }else $('search-input').blur();
    topWrap.setAttribute('aria-hidden',String(collapsed));
    queryChrome.setAttribute('aria-hidden',String(collapsed));
    compactBar.setAttribute('aria-hidden',String(!collapsed));
    if(immediate||reduced){
      chromeAnimating=false;
      app.classList.remove('chrome-expanding');
      app.classList.toggle('home-collapsed',collapsed);
      topWrap.style.transition='';topWrap.style.height=collapsed?'0px':'';topWrap.style.visibility=collapsed?'hidden':'';topWrap.scrollTop=0;
      queryChrome.style.transition='';queryChrome.style.height=collapsed?'0px':'';queryChrome.style.visibility=collapsed?'hidden':'';queryChrome.scrollTop=0;
      compactBar.style.transition='';compactBar.classList.remove('compact-pre');compactBar.classList.toggle('hidden',!collapsed);compactBar.style.height='';compactBar.style.visibility='';
      return true;
    }
    chromeAnimating=true;
    if(collapsed){
      const startTopH=topWrap.getBoundingClientRect().height;
      const startPanelH=queryChrome.getBoundingClientRect().height;
      const startCompactH=compactBar.classList.contains('hidden')?0:compactBar.getBoundingClientRect().height;
      compactBar.classList.add('compact-pre');
      compactBar.classList.remove('hidden');
      compactBar.style.transition='none';
      compactBar.style.visibility='visible';
      compactBar.style.height='auto';
      const targetCompactH=compactInner.offsetHeight||57;
      topWrap.style.transition='none';topWrap.style.visibility='visible';topWrap.style.height=startTopH+'px';
      queryChrome.style.transition='none';queryChrome.style.visibility='visible';queryChrome.style.height=startPanelH+'px';
      compactBar.style.height=startCompactH+'px';
      void getComputedStyle(queryChrome).height;
      requestAnimationFrame(()=>{
        if(token!==chromeAnimToken)return;
        topWrap.style.transition='';queryChrome.style.transition='';compactBar.style.transition='';
        compactBar.classList.remove('compact-pre');
        app.classList.remove('chrome-expanding');
        app.classList.add('home-collapsed');
        topWrap.style.height='0px';
        queryChrome.style.height='0px';
        compactBar.style.height=targetCompactH+'px';
        chromeAnimTimer=setTimeout(()=>{
          if(token!==chromeAnimToken)return;
          chromeAnimating=false;
          topWrap.style.visibility='hidden';
          queryChrome.style.visibility='hidden';
          compactBar.style.height='';
          updateHomeChromeOnScroll();
        },320);
      });
    }else{
      const startTopH=topWrap.getBoundingClientRect().height;
      const startPanelH=queryChrome.getBoundingClientRect().height;
      const startCompactH=compactBar.classList.contains('hidden')?0:compactBar.getBoundingClientRect().height;
      topWrap.style.transition='none';topWrap.style.visibility='visible';topWrap.style.height='auto';
      queryChrome.style.transition='none';queryChrome.style.visibility='visible';queryChrome.style.height='auto';
      const targetTopH=topWrap.scrollHeight;
      const targetPanelH=queryChrome.scrollHeight;
      topWrap.style.height=startTopH+'px';
      queryChrome.style.height=startPanelH+'px';
      compactBar.style.transition='none';compactBar.style.visibility='visible';compactBar.style.height=startCompactH+'px';
      void getComputedStyle(queryChrome).height;
      requestAnimationFrame(()=>{
        if(token!==chromeAnimToken)return;
        topWrap.style.transition='';queryChrome.style.transition='';compactBar.style.transition='';
        app.classList.remove('home-collapsed');
        app.classList.add('chrome-expanding');
        topWrap.style.height=targetTopH+'px';
        queryChrome.style.height=targetPanelH+'px';
        compactBar.style.height='0px';
        chromeAnimTimer=setTimeout(()=>{
          if(token!==chromeAnimToken)return;
          chromeAnimating=false;
          app.classList.remove('chrome-expanding');
          topWrap.style.height='';topWrap.style.visibility='';topWrap.scrollTop=0;
          queryChrome.style.height='';queryChrome.style.visibility='';queryChrome.scrollTop=0;
          compactBar.classList.add('hidden');compactBar.style.height='';compactBar.style.visibility='';
        },320);
      });
    }
    return true;
  }
  function revealHomeChrome(focusSearch){
    setHomeChromeCollapsed(false);
    const scroller=$('results-scroll');
    if(scroller.scrollTop!==0)scroller.scrollTop=0;
    if(focusSearch)requestAnimationFrame(()=>{try{$('search-input').focus({preventScroll:true})}catch(e){$('search-input').focus()}$('topbar-wrap').scrollTop=0;$('query-chrome').scrollTop=0});
  }
  function syncHomeChromeWithScroll(){
    if(state.tab!=='query'||chromeAnimating)return;
    const scroller=$('results-scroll'),y=scroller.scrollTop;
    if(homeChromeCollapsed){
      if(y<=2&&scroller.scrollHeight>scroller.clientHeight+48)setHomeChromeCollapsed(false);
    }else if(y>=28&&canCollapseHomeChrome())setHomeChromeCollapsed(true);
  }
  function updateHomeChromeOnScroll(){
    syncHomeChromeWithScroll();
    if(chromeScrollFrame)return;
    chromeScrollFrame=requestAnimationFrame(()=>{
      chromeScrollFrame=0;
      syncHomeChromeWithScroll();
    });
  }
  function invalidate(){generation++;requests={};latestSearch='';latestDetail='';latestHistory='';latestStats='';latestDatabases='';latestDiagnostics='';latestMigrate='';latestRename='';latestSuggest='';latestAdvCount='';latestPresets='';latestNote='';clearTimeout(timer);clearTimeout(spinnerTimer);clearTimeout(recentSettleTimer);clearTimeout(suggestTimer);clearTimeout(countTimer);loading=false}
  function validStats(data){return !!data&&typeof data==='object'&&typeof data.databaseId==='string'}
  function refreshStats(meta){latestStats=send('getStats',[],meta)}
  function refreshDatabases(){latestDatabases=send('getDatabases');send('listTrashedDatabases',[]);}
  function refreshDiagnostics(){if(!ready||busy()||!state.databaseId){diagnosticsData=null;renderDiagnostics(null);return}latestDiagnostics=send('getDiagnostics',[state.databaseId])}
  function showDatabaseError(message){$('database-error').innerHTML=esc(message)+'<br><button id="retry-databases" class="database-error-retry">重新读取数据库</button>';$('database-error').classList.remove('hidden');$('retry-databases').onclick=retryLoad;if(!ready){$('data-status').textContent='读取未完成，可重试或重新导入';$('database-list').innerHTML='<div class="database-loading">数据库暂时无法读取</div>';$('results').innerHTML='<div class="error-note">'+esc(message)+'<br><button id="retry-initial" class="database-error-retry">重新读取</button></div>';$('retry-initial').onclick=retryLoad;updateFilters()}}
  function retryLoad(){if(busy())return;$('database-error').classList.add('hidden');$('database-list').innerHTML='<div class="database-loading">正在读取数据库列表</div>';if(!ready){invalidate();initializing=true;stateLoaded=false;statsLoaded=false;$('results').innerHTML='<div class="loading"><span class="spinner"></span>正在打开本地数据库</div>';send('loadState')}refreshStats();refreshDatabases()}
  function resetForDatabase(data){setHomeChromeCollapsed(false,true);clearResultContext();boxHighlightId=null;boxHighlightScrolled=false;dialNudgeActive=false;detailEditMode=false;syncDetailEditToggle();activeFieldEdit=null;activeBoxSummary=null;state.query='';state.mode='all';state.advanced=emptyAdvanced();state.detailId=null;state.scroll=0;restoreScroll=null;currentRows=[];currentDetail=null;historyRows=[];filterPresets=[];diagnosticsData=null;total=0;more=false;state.databaseId=String(data.databaseId||'');$('search-input').value='';$('advanced-modal').classList.add('hidden');$('migrate-modal').classList.add('hidden');$('input-modal').classList.add('hidden');$('note-modal').classList.add('hidden');if($('field-edit-modal'))$('field-edit-modal').classList.add('hidden');if($('box-profile-modal'))$('box-profile-modal').classList.add('hidden');if($('box-photo-overlay'))$('box-photo-overlay').classList.add('hidden');$('detail').classList.add('hidden');$('detail-content').innerHTML='';$('copy-all').disabled=true;$('copy-brief').disabled=true;$('history-list').innerHTML='';$('results').innerHTML='<div class="loading"><span class="spinner"></span>正在打开当前数据库</div>';updateFilters();updateAdvancedUI();updateStats(data);renderDiagnostics(null);updateBackToTop();if(!state.databaseId){renderRows();renderHistory()}save()}
  function showFreshHome(){if(!ready||busy()){appOpenedPending=true;return}appOpenedPending=false;invalidate();resetForDatabase(stats);$('qr-overlay').classList.add('hidden');$('confirm-modal').classList.add('hidden');$('search-input').blur();$('results-scroll').scrollTop=0;switchTab('query');search(false);refreshHistory();refreshDatabases();save();window.onScanAvailable()}
  function drainPendingBarcode(){if(!ready||busy()||appOpenedPending||!pendingBarcode)return;const barcode=pendingBarcode;pendingBarcode='';boxHighlightId=null;closeDetail();resetAdvancedState();state.query=barcode;state.mode='scan';state.scroll=0;restoreScroll=null;$('search-input').value=state.query;updateFilters();switchTab('query');remember(state.query,'scan',0);search(false)}
  function drainPendingBatch(){if(!ready||busy()||appOpenedPending||!Array.isArray(pendingBatch)||!pendingBatch.length)return;const codes=pendingBatch;pendingBatch=null;lastBatchCodes=codes.slice();boxHighlightId=null;closeDetail();resetAdvancedState();clearResultContext();state.query='';state.mode='all';state.scroll=0;restoreScroll=null;$('search-input').value='';updateFilters();switchTab('query');if(!state.databaseId)return;loading=true;$('results').innerHTML='<div class="loading"><span class="spinner"></span>正在核对批量扫码条码</div>';$('results-count').textContent='';latestSearch=send('searchBatchScan',[JSON.stringify(codes),state.databaseId],{batch:true})}
  function flushAppOpened(){if(appOpenedPending&&ready&&!busy())showFreshHome()}
  function applyHydratedInitialState(src){
    if(!src||typeof src!=='object')return;
    if(src.theme==='dark'||src.theme==='light')state.theme=src.theme;
    if(src.skin)state.skin=normalizeSkin(src.skin);
    if(typeof src.highContrast==='boolean')state.highContrast=src.highContrast;
    if(src.boxFlipRowsUserSet===true&&typeof src.boxFlipRows==='boolean'){state.boxFlipRows=src.boxFlipRows;state.boxFlipRowsUserSet=true;}else{state.boxFlipRows=true;state.boxFlipRowsUserSet=false;}
    if(src.onboardingV31Done)state.onboardingV31Done=true;
    if(src.fontScale)state.fontScale=normalizeFontScale(src.fontScale);
    if(src.fontScaleUserSet===true||state.fontScale!=='normal')state.fontScaleUserSet=true;
    if(typeof src.autoCollapse==='boolean')state.autoCollapse=src.autoCollapse;
    if(typeof src.defaultAllFields==='boolean')state.defaultAllFields=src.defaultAllFields;
    if(typeof src.dialNudge==='boolean')state.dialNudge=src.dialNudge;
    if(src.recentQueriesByDb&&typeof src.recentQueriesByDb==='object')state.recentQueriesByDb=src.recentQueriesByDb;
    if(src.customFieldTags&&typeof src.customFieldTags==='object')state.customFieldTags=normalizeCustomTags(src.customFieldTags);
    if(Array.isArray(src.detailOuterTools))state.detailOuterTools=src.detailOuterTools.slice();
    if(Array.isArray(src.customTaskTags))state.customTaskTags=normalizeTagArray(src.customTaskTags,DEFAULT_TASK_TAGS);
    if(Array.isArray(src.surveySpecs)&&src.surveySpecs.length)state.surveySpecs=src.surveySpecs;
    if(Array.isArray(src.surveyBoxTags)&&src.surveyBoxTags.length)state.surveyBoxTags=src.surveyBoxTags;
    if(Array.isArray(src.surveySlotTags)&&src.surveySlotTags.length)state.surveySlotTags=src.surveySlotTags;
    if(typeof src.surveyStrictPrefix==='boolean')state.surveyStrictPrefix=src.surveyStrictPrefix;
    if(src.lastSurveySpec&&typeof src.lastSurveySpec==='object'&&src.lastSurveySpec.label)state.lastSurveySpec=src.lastSurveySpec;
    if(src.uiPrefs&&typeof src.uiPrefs==='object')state.uiPrefs=src.uiPrefs;
  }
  function scheduleDeferredInit(){
    setTimeout(()=>{
      if(!ready)return;
      refreshNativeSettings();
      send('getPermissionsStatus',[]);
      send('loadCustomTagsSync',[]);
      send('getAppLockStatus',[]);
      send('getCrashStatus',[]);
      if(state.databaseId)latestTasks=send('listTasks',[taskFilter,state.databaseId]);
      refreshDatabases();
    },1500);
  }
  function finishInitialization(){if(ready||!stateLoaded||!statsLoaded||!validStats(stats))return;applyHydratedInitialState(initialState);ready=true;renderCustomTagsSettings();renderDetailAndTaskPrefs();if(window.TSBridge&&window.TSBridge.available()){const cols=(getUiPrefs().homeDbCols||[]).join(',');if(cols)window.TSBridge.call('card.setCols',{colsCsv:cols}).catch(()=>{});}applyAppearance(state.theme==='dark');refreshNativeSettings();send('getPermissionsStatus',[]);send('loadCustomTagsSync',[]);send('getAppLockStatus',[]);send('getCrashStatus',[]);if(state.databaseId)latestTasks=send('listTasks',[taskFilter,state.databaseId]);if(!state.onboardingV31Done)openOnboarding();showFreshHome()}
  function updateFilters(){document.querySelectorAll('[data-mode]').forEach(el=>{let active=el.dataset.mode===state.mode||(state.mode==='boxExact'&&el.dataset.mode==='box');el.classList.toggle('active',active);el.setAttribute('aria-pressed',String(active));el.disabled=!ready||!state.databaseId});$('clear-search').classList.toggle('hidden',!state.query);$('search-input').inputMode=['account','asset','box','boxExact','scan'].includes(state.mode)?'numeric':'search';$('search-input').disabled=!ready||!state.databaseId;$('scan-button').disabled=!ready||!state.databaseId;$('batch-scan-button').disabled=!ready||!state.databaseId;$('advanced-toggle').disabled=!ready||!state.databaseId||!state.fields.length;renderQuickHistoryBar()}
  const TOOL_REGISTRY=[
    {
      id:'metercheck',
      title:'台区核表',
      badge:'常用',
      desc:'拍表/导表一键核对台区 · 自动留照 GPS · 前缀防乱码与自定义语音播报',
      icon:'scan',
      action:()=>native('openMeterCheck',['',state.databaseId||''])
    },
    {
      id:'box-survey',
      title:'新台区表箱建档',
      badge:'一趟完活',
      desc:'自动定位 · 零打字隐患标签 · 漏扫核对 · 群汇报 · 多人协作合并',
      icon:'box',
      action:()=>openSurveyView()
    },
    {
      id:'nearby',
      title:'附近表箱雷达',
      badge:'定位',
      desc:'按已记录表箱 GPS 坐标由近及远排序，一键导航找箱并补全村名地标',
      icon:'radar',
      action:()=>openNearbyModal()
    },
    {
      id:'ovital',
      title:'奥维地图互联（双向）',
      badge:'KML',
      desc:'支持 KML/KMZ 导入导出 · 自选户号/资产号匹配直达用户详情页',
      icon:'map',
      action:()=>openOvitalModal('export')
    }
  ];
  function switchOvitalTab(tab){
    const isImp=tab==='import';
    if($('ov-tab-export')){$('ov-tab-export').classList.toggle('active',!isImp);$('ov-tab-export').setAttribute('aria-selected',String(!isImp));}
    if($('ov-tab-import')){$('ov-tab-import').classList.toggle('active',isImp);$('ov-tab-import').setAttribute('aria-selected',String(isImp));}
    if($('ov-pane-export'))$('ov-pane-export').classList.toggle('hidden',isImp);
    if($('ov-pane-import'))$('ov-pane-import').classList.toggle('hidden',!isImp);
  }
  function openOvitalModal(defaultTab){
    const modal=$('ovital-modal');
    if(!modal)return;
    modal.classList.remove('hidden');
    switchOvitalTab(defaultTab==='import'?'import':'export');
    if(ready&&state.databaseId&&window.TSBridge&&window.TSBridge.available()){
      if($('ovital-install-hint'))$('ovital-install-hint').textContent='正在统计当前数据库已定位点位…';
      window.TSBridge.call('ovital.summary',{databaseId:state.databaseId}).then(s=>{
        if($('ov-stat-boxes'))$('ov-stat-boxes').textContent=Number(s.locatedBoxes||0);
        if($('ov-stat-meters'))$('ov-stat-meters').textContent=Number(s.locatedMeters||0);
        if($('ov-stat-unloc'))$('ov-stat-unloc').textContent=Number(s.unlocatedMeters||0);
        if($('ov-c-pv'))$('ov-c-pv').textContent=Number(s.pvMeters||0);
        if($('ov-c-ev'))$('ov-c-ev').textContent=Number(s.evMeters||0);
        if($('ov-c-issue'))$('ov-c-issue').textContent=Number(s.issueMeters||0);
        if($('ov-c-replace'))$('ov-c-replace').textContent=Number(s.replaceMeters||0);
        if($('ov-c-three'))$('ov-c-three').textContent=Number(s.threeMeters||0);
        if($('ov-c-normal'))$('ov-c-normal').textContent=Number(s.normalMeters||0);
        const sel=$('ov-area-select');
        if(sel&&Array.isArray(s.areas)){
          const cur=sel.value;
          sel.innerHTML='<option value="">全部台区</option>'+s.areas.map(a=>'<option value="'+esc(a)+'">'+esc(a)+'</option>').join('');
          sel.value=cur||'';
        }
        if(s.stagedKmlName&&$('ov-imp-file-pill')){
          $('ov-imp-file-pill').textContent='已选文件：'+s.stagedKmlName;
          $('ov-imp-file-pill').classList.remove('hidden');
        }
        if($('ovital-install-hint')){
          $('ovital-install-hint').textContent=s.ovitalInstalled
            ?'✓ 已检测到奥维互动地图，点击下方即可一键推送导入。'
            :'未检测到奥维互动地图，仍可先「发微信/分享」或「存本地」。';
        }
      }).catch(e=>{
        if($('ovital-install-hint'))$('ovital-install-hint').textContent='统计失败：'+e.message;
      });
    }else if($('ovital-install-hint')){
      $('ovital-install-hint').textContent='请先打开或导入一份数据库后再导出/匹配点位。';
    }
  }
  function getKmlImportOptions(){
    const checked=document.querySelector('input[name="ov-imp-match"]:checked');
    return {
      databaseId:state.databaseId||'',
      matchMode:checked?checked.value:'account_then_asset',
      sourceCoordSys:($('ov-imp-coord')&&$('ov-imp-coord').value)||'auto',
      linkSameBox:!($('ov-imp-link-box')&&!$('ov-imp-link-box').checked),
      protectManual:!($('ov-imp-protect-manual')&&!$('ov-imp-protect-manual').checked)
    };
  }
  function runKmlImportPreview(){
    if(!window.TSBridge||!window.TSBridge.available())return;
    const prev=$('ov-imp-preview');
    if(prev){prev.classList.remove('hidden');prev.innerHTML='正在解析并按所选规则匹配…';}
    window.TSBridge.call('ovital.previewImport',getKmlImportOptions()).then(res=>{
      const ok=Number(res.matchedPoints||0)>0;
      if($('ov-imp-commit-btn'))$('ov-imp-commit-btn').disabled=!ok;
      const modeTxt=res.matchMode==='account_only'?'仅按户号':(res.matchMode==='asset_only'?'仅按资产号':'户号优先+资产号');
      let html='<div>文件：<strong>'+esc(res.fileName||'KML')+'</strong> · 规则：'+modeTxt+' · 坐标：'+esc(res.sourceCoordSys)+'</div>'
        +'<div>有效点位 <strong>'+Number(res.uniquePoints||0)+'</strong> 个'+(res.duplicatesRemoved?'（自动去重 '+res.duplicatesRemoved+' 个）':'')+'</div>'
        +'<div>精准命中 <strong>'+Number(res.matchedUsers||0)+'</strong> 户 / 覆盖 <strong>'+Number(res.matchedBoxes||0)+'</strong> 个表箱 | 未匹配 '+Number(res.unmatchedPoints||0)+' 个'+(res.protectedSkipped?' | 保护跳过 '+res.protectedSkipped+' 户':'')+(res.photosImported?' | 含照片 '+res.photosImported+' 张':'')+'</div>';
      if(Array.isArray(res.samples)&&res.samples.length){
        html+='<div class="ov-imp-sample">匹配示例（前 '+res.samples.length+' 条）：<br>'
          +res.samples.map(s=>'• ['+esc(s.hitVia)+'] '+esc(s.name||'未填')+'（'+esc(s.account)+'）← '+esc(s.pointName)).join('<br>')+'</div>';
      }else if(!ok){
        html+='<div class="ov-imp-err">未按当前规则匹配到用户。请确认 KML 内包含户号/电表资产号，或切换匹配规则后重试。</div>';
      }
      if(prev)prev.innerHTML=html;
    }).catch(e=>{
      if($('ov-imp-commit-btn'))$('ov-imp-commit-btn').disabled=true;
      if(prev){prev.classList.remove('hidden');prev.innerHTML='<span class="ov-imp-err">预览失败：'+esc(e.message)+'</span>';}
    });
  }
  if($('ov-tab-export'))$('ov-tab-export').onclick=()=>switchOvitalTab('export');
  if($('ov-tab-import'))$('ov-tab-import').onclick=()=>switchOvitalTab('import');
  if($('ov-imp-pick-btn'))$('ov-imp-pick-btn').onclick=()=>native('pickKmlFile',[]);
  if($('ov-imp-preview-btn'))$('ov-imp-preview-btn').onclick=()=>runKmlImportPreview();
  if($('ov-imp-commit-btn'))$('ov-imp-commit-btn').onclick=()=>{
    if(!window.TSBridge||!window.TSBridge.available())return;
    $('ov-imp-commit-btn').disabled=true;
    window.TSBridge.call('ovital.commitImport',getKmlImportOptions()).then(res=>{
      const phTxt=Number(res.photosImported||0)>0?(' · 同步照片 '+res.photosImported+' 张'):'';
      toast('导入成功：已定位 '+Number(res.matchedUsers||0)+' 户 / '+Number(res.matchedBoxes||0)+' 个表箱'+phTxt,{type:'success'});
      $('ovital-modal').classList.add('hidden');
      if(state.detailId)latestDetail=send('getDetail',[Number(state.detailId),state.databaseId]);
      search(false);
    }).catch(e=>{
      $('ov-imp-commit-btn').disabled=false;
      toast(e.message||'导入失败',{type:'error'});
    });
  };
  if($('ov-imp-close-btn'))$('ov-imp-close-btn').onclick=()=>$('ovital-modal').classList.add('hidden');
  document.querySelectorAll('input[name="ov-imp-match"]').forEach(r=>r.onchange=()=>{
    if($('ov-imp-file-pill')&&!$('ov-imp-file-pill').classList.contains('hidden'))runKmlImportPreview();
  });
  function dispatchOvitalAction(action){
    if(!window.TSBridge||!window.TSBridge.available()){toast('请在安卓 App 内使用奥维互联');return}
    const cats=[];
    document.querySelectorAll('#ov-cats-group input[type="checkbox"]').forEach(cb=>{if(cb.checked)cats.push(cb.value);});
    if(!cats.length){toast('请至少勾选一个分类');return}
    const mode=($('ov-mode-select')&&$('ov-mode-select').value)||'box_cat';
    const params={
      databaseId:state.databaseId,
      areaFilter:($('ov-area-select')&&$('ov-area-select').value)||'',
      categoriesCsv:cats.join(','),
      byBox:mode.startsWith('box_'),
      useGcj02:(($('ov-coord-select')&&$('ov-coord-select').value)==='gcj02'),
      groupByDistrict:mode.endsWith('_area'),
      maskPhone:!($('ov-mask-phone')&&!$('ov-mask-phone').checked),
      includePhotos:!($('ov-include-photos')&&!$('ov-include-photos').checked)
    };
    const route=action==='share'?'ovital.share':action==='save'?'ovital.save':'ovital.push';
    toast('正在打包 '+params.categoriesCsv.split(',').length+' 类已定位点位'+(params.includePhotos?'（含照片附件）':'')+'…');
    window.TSBridge.call(route,params).then(res=>{
      const phTxt=Number(res.photoCount||0)>0?(' · 含 '+res.photoCount+' 张附件图'):'';
      toast('已生成 '+res.fileName+'（'+res.pointCount+' 个标点 / '+res.meterCount+' 户'+phTxt+'）',{type:'success'});
    }).catch(e=>toast(e.message||'导出失败',{type:'error'}));
  }
  if($('ov-btn-push'))$('ov-btn-push').onclick=()=>dispatchOvitalAction('push');
  if($('ov-btn-share'))$('ov-btn-share').onclick=()=>dispatchOvitalAction('share');
  if($('ov-btn-save'))$('ov-btn-save').onclick=()=>dispatchOvitalAction('save');
  if($('ov-btn-close'))$('ov-btn-close').onclick=()=>$('ovital-modal').classList.add('hidden');
  if($('open-ovital-data'))$('open-ovital-data').onclick=()=>openOvitalModal('export');
  if($('advanced-kml-btn'))$('advanced-kml-btn').onclick=()=>openOvitalModal('export');
  function renderToolbox(){
    const grid=$('toolbox-grid'),cnt=$('toolbox-count');
    if(!grid)return;
    if(cnt)cnt.textContent=TOOL_REGISTRY.length+' 个可用';
    const cards=TOOL_REGISTRY.map((t,i)=>'<button type="button" class="tool-card" data-tool-idx="'+i+'"><span class="tool-card-icon">'+icon(t.icon||'grid')+'</span><span class="tool-card-body"><span class="tool-card-title-row"><strong>'+esc(t.title)+'</strong>'+(t.badge?'<span class="tool-card-badge">'+esc(t.badge)+'</span>':'')+'</span><p>'+esc(t.desc||'')+'</p></span><svg class="tool-card-arrow" aria-hidden="true"><use href="#i-chevron"/></svg></button>').join('');
    const slot='<div class="tool-card-placeholder"><span class="tool-card-placeholder-icon">+</span><div><strong>更多小工具预留位</strong><small>后续开发的新程序将直接集成在这里，打开即可用</small></div></div>';
    grid.innerHTML=cards+slot;
    grid.querySelectorAll('[data-tool-idx]').forEach(btn=>{
      btn.onclick=()=>{const t=TOOL_REGISTRY[Number(btn.dataset.toolIdx)];if(t&&typeof t.action==='function')t.action();};
    });
  }
  async function refreshCoreStatusCard(){
    const el=$('v4-core-stats');
    if(!el||!window.TSBridge||!window.TSBridge.available())return;
    try{
      const [sys,cam,media,cfg]=await Promise.all([
        window.TSBridge.call('system.info'),
        window.TSBridge.call('camera.lenses'),
        window.TSBridge.call('media.stats'),
        window.TSBridge.call('settings.schema')
      ]);
      const lensText=Array.isArray(cam.lenses)&&cam.lenses.length
        ?cam.lenses.map(l=>esc(l.label)).join(' / ')
        :(Number(cam.lensCount||0)+' 镜');
      const mb=((Number(media.boxPhotoBytes||0))/(1024*1024)).toFixed(2);
      el.innerHTML='<strong>v'+esc(sys.version||'4.0.0')+' 内核已启用</strong> · Schema v'+Number(cfg.schemaVersion||4)
        +'<br>Camera2 探测：'+lensText+'（变焦 '+esc(cam.minZoom)+'×–'+esc(cam.maxZoom)+'×'+(cam.supportsZoomRatio?'，原生平滑融合':'')+'）'
        +'<br>磁盘媒体库：'+Number(media.boxPhotoFiles||0)+' 张表箱照（'+mb+' MB，已去 Base64 膨胀）';
    }catch(e){
      el.innerHTML='<strong>v4.0 内核状态</strong> · '+esc(e.message||'读取中');
    }
  }
  const SETTINGS_CAT_TITLES={display:'外观与显示定制',scan:'扫码与播报规则',field:'外勤偏好与快捷标签',sync:'数据分享与班组同步',services:'地图与识图服务',about:'权限、安全与维护'};
  let activeSettingsCat='';
  let settingsFlashTimer=0;
  let autoGpsPermWarned=false;
  let activeRuntimeLogCat='ALL';
  window.addEventListener('error',e=>{
    try{
      const m=String((e&&e.message)||'JS Error')+(e&&e.lineno?(' @L'+e.lineno):'');
      if(window.Android&&typeof window.Android.logJsError==='function')window.Android.logJsError(m);
    }catch(_){}
  });
  window.addEventListener('unhandledrejection',e=>{
    try{
      const r=e&&e.reason;
      const m='PromiseRejected: '+String(r&&r.message?r.message:r||'unknown');
      if(window.Android&&typeof window.Android.logJsError==='function')window.Android.logJsError(m);
    }catch(_){}
  });
  function updateSettingsCategorySummaries(){
    const setBadge=(id,text,tone)=>{
      const el=$(id);if(!el)return;
      el.textContent=text;
      el.className='settings-cat-state'+(tone?' '+tone:'');
    };
    const skinTxt=SKINS[normalizeSkin(state.skin)]||'工业深蓝';
    const fontTxt=FONT_SCALES[normalizeFontScale(state.fontScale)]||'标准';
    setBadge('cat-state-display',skinTxt+' · '+fontTxt+(state.theme==='dark'?' · 深色':''),(state.theme==='dark'||state.highContrast)?'info':'');
    const streamTxt=nativeSettings.scanAudioStream==='alarm'?'闹钟外放':'媒体音量';
    const cdSec=(Number(nativeSettings.batchCooldownMs||1800)/1000).toFixed(1)+'s';
    setBadge('cat-state-scan',streamTxt+' · '+cdSec,nativeSettings.scanAudioStream==='alarm'?'info':'');
    const gpsTxt=nativeSettings.autoScanGps!==false?'自动GPS开':'自动GPS关';
    const tags=getCustomTags();
    const tagCount=(tags.tool.length+tags.mount.length+tags.visit.length+getCustomTaskTags().length);
    setBadge('cat-state-field',gpsTxt+' · '+tagCount+'枚标签',nativeSettings.autoScanGps!==false?'ok':'');
    const {davOn,amapOn,bdOn,bdPaused}=getNetServiceStates();
    setBadge('cat-state-sync',davOn?'WebDAV 在线':'未配置',davOn?'ok':'');
    if(amapOn&&bdOn)setBadge('cat-state-services','高德/百度已配齐','ok');
    else if(amapOn)setBadge('cat-state-services','高德在线','info');
    else if(bdOn)setBadge('cat-state-services','百度识图在线','info');
    else if(bdPaused)setBadge('cat-state-services','百度已停用','warn');
    else setBadge('cat-state-services','未配置','');
    const miss=[!permStatus.camera,!permStatus.location,!permStatus.audio,permStatus.storage===false].filter(Boolean).length;
    setBadge('cat-state-about',permStatus.allGranted?'权限全绿':(miss?'缺 '+miss+' 项权限':'权限待检'),permStatus.allGranted?'ok':'warn');
  }
  const SETTINGS_INDEX=[
    {id:'skin',title:'主题皮肤切换',sub:'工业深蓝 / 国网绿 / 强光铁黑',cat:'',anchor:'sr-skin',py:'zhuti pifu zt pf lv lan hei guowang tiehei gongye yanse skin theme color',val:()=>SKINS[normalizeSkin(state.skin)]},
    {id:'theme',title:'夜间深色模式',sub:'暗光楼道与夜间抢修护眼切换',cat:'display',anchor:'sr-theme',py:'yejian shense anhei heiye yj ss ah dark night theme',val:()=>state.theme==='dark'?'已开启':'浅色'},
    {id:'contrast',title:'户外强光高对比模式',sub:'烈日下强化 1.5px 边框与文字清晰度',cat:'display',anchor:'sr-high-contrast',py:'huwai qiangguang gaoduibi hw qg gdb contrast sunlight',val:()=>state.highContrast?'已开启':'标准'},
    {id:'font',title:'字体大小（5档长辈字号）',sub:'小号 / 标准 / 偏大 / 大字号 / 超大',cat:'display',anchor:'sr-font-size',py:'ziti daxiao zihao changbei laoren zt dx zh cb lr font size elder xlarge',val:()=>FONT_SCALES[normalizeFontScale(state.fontScale)]},
    {id:'collapse',title:'首页上滑自动收起搜索框',sub:'关闭后始终固定顶部搜索栏',cat:'display',anchor:'sr-auto-collapse',py:'shouye shanghua zidong shouqi sousuo sy sh sq collapse',val:()=>state.autoCollapse?'已开启':'固定顶部'},
    {id:'home-tags',title:'首页标签与数据库列定制',sub:'勾选数据库自带列徽章、折行与布尔简写',cat:'display',anchor:'ui-customizer-group',subTab:'home',py:'shouye biaoqian shujuku lie huizhang dingzhi sy bq lie dz',val:()=>((getUiPrefs().homeDbCols||[]).length+' 个自定义列')},
    {id:'detail-actions',title:'详情页快捷按钮与标签栏',sub:'自定义外排3键与精简标签模式',cat:'display',anchor:'ui-customizer-group',subTab:'detailActions',py:'xiangqing anniu kuaijie xq an button',val:()=>getUiPrefs().detailCompactTags?'精简模式':'全部展开'},
    {id:'detail-slots',title:'详情页内容区块显隐与排序',sub:'调整小地图、备注、表箱档案先后顺序',cat:'display',anchor:'ui-customizer-group',subTab:'detailSlots',py:'xiangqing qukuai shunxu paixu buju xq qk sx bj',val:()=>'可排序'},
    {id:'task-tags',title:'今日任务类型标签',sub:'换表 / 查线损 / 查费控等长按跷跷板删标',cat:'display',anchor:'ui-customizer-group',subTab:'taskTags',py:'jinri renwu biaoqian rw bq task tags',val:()=>getCustomTaskTags().length+' 枚'},
    {id:'beep',title:'扫码成功提示音',sub:'清脆双音“嘀-哒”与重码提醒声',cat:'scan',anchor:'sr-beep',py:'saoma tishiyin shengyin sm tsy sy sound beep',val:()=>nativeSettings.scanBeepEnabled!==false?'已开启':'已关闭'},
    {id:'audio-stream',title:'提示音输出通道（闹钟外放）',sub:'静音或戴耳机时切闹钟强提醒外放',cat:'scan',anchor:'sr-audio-stream',py:'shengyin shuchu tongdao naozhong waifang meiti sy td nz wf alarm media',val:()=>nativeSettings.scanAudioStream==='alarm'?'闹钟外放':'媒体音量'},
    {id:'sound-loud',title:'提示音量风格（户外洪亮）',sub:'户外洪亮 / 标准清晰 + 现场试听诊断',cat:'scan',anchor:'sr-sound-loud',py:'yinliang fengge huwai hongliang shiting yl hl st loud',val:()=>nativeSettings.scanSoundLoud!==false?'户外洪亮':'标准清晰'},
    {id:'vibrate',title:'扫码震动反馈',sub:'扫码命中给予扎实脉冲震动',cat:'scan',anchor:'sr-vibrate',py:'saoma zhendong fankui sm zd fk vibrate',val:()=>nativeSettings.scanVibrateEnabled!==false?'已开启':'已关闭'},
    {id:'tts',title:'扫码语音播报核对',sub:'自定义播报户名、行列、电表/户号尾号与待消缺',cat:'scan',anchor:'sr-scan-tts',py:'yuyin bobao hedui weihao yy bb wh tts voice speech',val:()=>nativeSettings.scanTtsEnabled!==false?'已开启':'已关闭'},
    {id:'tts-tail',title:'尾号播报位数',sub:'选择语音播报后 4 / 5 / 6 位数字',cat:'scan',anchor:'sr-tts-tail',py:'weihao weishu shuliang wh ws sl 4 5 6 tail',val:()=>'后'+getTtsTailLen()+'位'},
    {id:'torch',title:'进扫码默认开启补光灯',sub:'昏暗楼道、地下室自动常亮手电筒',cat:'scan',anchor:'sr-torch',py:'buguangdeng shoudiantong zhaoming bgd sdt torch flash',val:()=>nativeSettings.scanDefaultTorch?'自动开启':'手动开关'},
    {id:'zoom',title:'近距扫码默认 2× 防虚焦',sub:'大底镜头贴近表箱自动切 2 倍中距',cat:'scan',anchor:'sr-closeup-zoom',py:'fangxujiao changjiao bianjiao 2x fxj cj bj zoom',val:()=>nativeSettings.scanCloseupZoom?'默认 2×':'默认 1×'},
    {id:'cooldown',title:'连续扫码同码防重冷却时间',sub:'调节连扫间隔与防重频率（0.8s / 1.8s / 3.0s）',cat:'scan',anchor:'sr-cooldown',py:'liansao shuliang fangchong lengque shijian ls sl fc lq cooldown batch',val:()=>(Number(nativeSettings.batchCooldownMs||1800)/1000).toFixed(1)+'秒'},
    {id:'survey-prefix',title:'表箱建档严格前缀校验',sub:'按全局前缀白名单拦截建档乱码与串码',cat:'scan',anchor:'sr-survey-prefix',py:'jiandang qianzhui jiaoyan baimingdan jd qz jy prefix',val:()=>state.surveyStrictPrefix?'严格校验':'已关闭'},
    {id:'default-all',title:'搜索框默认匹配全部字段',sub:'直接搜索台区、地址、线路等全表列',cat:'field',anchor:'sr-default-all',py:'sousuo quanbu ziduan quanbiao ss qb zd',val:()=>state.defaultAllFields?'全表搜索':'仅核心字段'},
    {id:'dial-nudge',title:'拨号返回后提醒补充备注',sub:'挂断电话回到详情页提示顺手记录备注',cat:'field',anchor:'sr-dial-nudge',py:'bohao dianhua beizhu tixing bh dh bz dial',val:()=>state.dialNudge?'已开启':'已关闭'},
    {id:'preserve-bg',title:'切后台 / 锁屏保留页面',sub:'切微信看消息不丢当前查表或建档现场',cat:'field',anchor:'sr-preserve-bg',py:'houtai suoping baoliu xianchang ht sp bl background',val:()=>nativeSettings.preserveOnBackground!==false?'保留现场':'回首页'},
    {id:'auto-gps',title:'扫码命中自动记录 GPS 定位',sub:'扫中条码后台静默保存表箱高精度坐标',cat:'field',anchor:'sr-auto-gps',py:'gps dingwei zuobiao zidong dw zb location',val:()=>nativeSettings.autoScanGps!==false?'已开启':'已关闭'},
    {id:'tags-tool',title:'表箱带工具预警标签',sub:'梯子 / 挂锁 / 三角钥匙等同箱共享标签',cat:'field',anchor:'sr-tags-tool',py:'gongju yujing biaoqian tizi yaoshi gj yj bq',val:()=>getCustomTags().tool.length+' 枚'},
    {id:'tags-mount',title:'表箱挂载方位标签',sub:'东墙外侧 / 院内 / 走廊等方位快捷词',cat:'field',anchor:'sr-tags-mount',py:'guazai fangwei biaoqian gz fw bq',val:()=>getCustomTags().mount.length+' 枚'},
    {id:'tags-visit',title:'客户上门防扑空标签',sub:'老人独居 / 院内有狗等上门提醒短语',cat:'field',anchor:'sr-tags-visit',py:'shangmen fangpukong duanyu beizhu sm fpk dy',val:()=>getCustomTags().visit.length+' 枚'},
    {id:'webdav',title:'坚果云 / WebDAV 班组云同步',sub:'配置地址、账号、应用密码、加密口令与扫码导入',cat:'sync',anchor:'set-group-webdav',py:'jianguoyun webdav yuntongbu tongbu banzu jgy tb dav cloud sync',val:()=>nativeSettings.webDavConfigured?'在线':'未配置'},
    {id:'webdav-auto',title:'扫码/改备注后自动后台同步',sub:'有网自动上传本机增量并拉取同事更新',cat:'sync',anchor:'sr-webdav-auto',py:'zidong tongbu houtai jianguoyun zdtb webdav',val:()=>nativeSettings.webDavAutoSync!==false?'已开启':'手动'},
    {id:'bundle',title:'班组扫码一键导入（配置 + 加密台账）',sub:'打包上传加密库与全部设置 / 扫码一键继承',cat:'sync',anchor:'set-group-bundle',py:'banzu fenxiang jicheng erweima dabao taizhang bz fx jc ewm qr bundle',val:()=>nativeSettings.webDavConfigured?'可用':'需配WebDAV'},
    {id:'notes-backup',title:'备注/坐标加密备份包',sub:'导出或导入本地备注与表箱坐标加密备份包',cat:'sync',anchor:'data-tools-card',py:'beizhu zuobiao beifen daochu daoru bz zb bf backup',val:()=>'加密备份'},
    {id:'diff-compare',title:'对比新旧台账差异',sub:'核查新增户、减少户、换表与改号变化',cat:'sync',anchor:'data-tools-card',py:'duibi xinjiu taizhang chayi db xj tz cy diff',val:()=>'差异核查'},
    {id:'merge-snapshot',title:'增量更新当前库与快照回滚',sub:'增量合并台账并支持最近 3 份本地快照回滚',cat:'sync',anchor:'data-tools-card',py:'zengliang gengxin kuaizhao huigun zl gx kz hg merge snapshot',val:()=>'防误回滚'},
    {id:'amap',title:'高德地图 SDK 增强（Web Key）',sub:'中文地标水印、地址精准编码与表箱静态小地图',cat:'services',anchor:'set-group-amap',py:'gaode ditu sdk key dibiao xiaoditu gd dt amap map',val:()=>nativeSettings.amapKeySet?'在线':'未配置'},
    {id:'baidu-ocr',title:'百度云高精度识图（OCR）',sub:'查看在线状态并直达「台区核表」配置 API/Secret Key',cat:'services',anchor:'set-group-baidu',py:'baidu shitu ocr yunduan shibie hebiaogaojingdu bd st sb baidu',val:()=>nativeSettings.baiduOcrConfigured?'在线':(nativeSettings.baiduOcrHasKeys?'已停用':'未配置')},
    {id:'perms',title:'权限状态一键体检',sub:'检查相机、精准定位、麦克风权限是否全绿',cat:'about',anchor:'perm-check-card',py:'quanxian tijian xiangji dingwei maikefeng qx tj perm',val:()=>permStatus.allGranted?'权限全绿':'待开启'},
    {id:'app-lock',title:'应用锁（PIN 密码与指纹解锁）',sub:'防止手机借出遗失泄露台账与客户电话',cat:'about',anchor:'sr-app-lock',py:'yingyongsuo mima pin zhiwen mianrong anquan yys mm zw lock',val:()=>appLockState.enabled?'已开启':'未开启'},
    {id:'privacy',title:'隐私政策与权限说明',sub:'查看本地存储原则与按需联网服务说明',cat:'about',anchor:'sr-privacy',py:'yinsi zhengce quanxian shuoming ys zc privacy',val:()=>'查看'},
    {id:'update',title:'检查更新与自动检测新版',sub:'检测新版本与打开蒲公英官方下载页',cat:'about',anchor:'sr-auto-update',py:'gengxin xinban pugongying xiazai gx xb pgy update',val:()=>nativeSettings.autoCheckUpdate!==false?'自动检测':'手动'},
    {id:'crash',title:'运行日志与问题反馈（诊断报告）',sub:'查看近期定位/扫码/同步/异常运行日志，一键分享脱敏报告文件',cat:'about',anchor:'sr-crash',py:'yunxing rizhi fankui bengkui zhenduan baogao dingwei yxrz rz fk bk zd crash log',val:()=>'日志'},
    {id:'cache',title:'清理导入临时解析缓存',sub:'释放表格导入临时残余，不影响台账与备注',cat:'about',anchor:'sr-clear-cache',py:'huancun qingli linshi shifang hc ql cache clear',val:()=>'清理'},
    {id:'reset',title:'恢复默认外观与扫码设置',sub:'重置皮肤、字号、深色与扫码反馈（不删数据）',cat:'about',anchor:'sr-reset',py:'huifu moren chongzhi hf mr cz reset',val:()=>'重置'},
    {id:'onboarding',title:'重新查看新手引导',sub:'3 屏速览模板导入、扫码导航与隐私机制',cat:'about',anchor:'sr-onboarding',py:'xinshou yindao jiaocheng bangzhu xs yd jc help',val:()=>'3屏'}
  ];
  function flashSettingAnchor(anchorId){
    if(!anchorId)return;
    clearTimeout(settingsFlashTimer);
    document.querySelectorAll('.ts-setting-flash').forEach(el=>el.classList.remove('ts-setting-flash'));
    const target=$(anchorId);
    if(!target)return;
    target.scrollIntoView({behavior:'smooth',block:'center'});
    void target.offsetWidth;
    target.classList.add('ts-setting-flash');
    settingsFlashTimer=setTimeout(()=>{target.classList.remove('ts-setting-flash');},1650);
  }
  function jumpToSetting(cat,anchorId,subTab){
    if($('net-status-modal'))$('net-status-modal').classList.add('hidden');
    if(state.tab!=='settings')switchTab('settings');
    if($('settings-cmdk-input'))$('settings-cmdk-input').value='';
    activeSettingsCat=cat||'';
    syncSettingsView();
    if(subTab){
      const tabBtn=document.querySelector('[data-cust-tab="'+subTab+'"]');
      if(tabBtn)tabBtn.click();
    }
    requestAnimationFrame(()=>{setTimeout(()=>flashSettingAnchor(anchorId),40);});
  }
  function syncSettingsView(){
    const inp=$('settings-cmdk-input'),menu=$('settings-cat-menu'),quick=$('settings-quick-card'),hitsBox=$('settings-search-results'),subBar=$('settings-sub-bar'),subTitle=$('settings-sub-title'),empty=$('settings-cmdk-empty'),priv=$('settings-privacy-card');
    const q=inp?String(inp.value||'').trim().toLowerCase():'';
    if($('settings-cmdk-clear'))$('settings-cmdk-clear').classList.toggle('hidden',!q);
    if(q){
      if(menu)menu.classList.add('hidden');
      if(quick)quick.classList.add('hidden');
      if(subBar)subBar.classList.add('hidden');
      if(priv)priv.classList.add('hidden');
      document.querySelectorAll('#view-settings .settings-group').forEach(grp=>grp.classList.add('hidden'));
      const tokens=q.split(/\s+/).filter(Boolean);
      const matches=SETTINGS_INDEX.filter(item=>{
        const catTitle=item.cat?(SETTINGS_CAT_TITLES[item.cat]||''):'高频快捷';
        const hay=(item.title+' '+item.sub+' '+catTitle+' '+item.py).toLowerCase();
        return tokens.every(tk=>hay.includes(tk));
      });
      if(hitsBox){
        hitsBox.classList.toggle('hidden',!matches.length);
        hitsBox.innerHTML=matches.map((it,idx)=>{
          const catTitle=it.cat?(SETTINGS_CAT_TITLES[it.cat]||''):'常用置顶';
          const val=typeof it.val==='function'?it.val():'';
          return '<button type="button" class="set-hit-item" data-set-hit="'+idx+'" role="option">'
            +'<span class="set-hit-body"><span class="set-hit-top"><strong>'+esc(it.title)+'</strong><span class="set-hit-cat">'+esc(catTitle)+'</span></span>'
            +'<span class="set-hit-sub">'+esc(it.sub)+'</span></span>'
            +(val?'<span class="set-hit-val">'+esc(val)+'</span>':'')
            +'<svg class="tool-card-arrow" aria-hidden="true"><use href="#i-chevron"/></svg></button>';
        }).join('');
        hitsBox.querySelectorAll('[data-set-hit]').forEach(btn=>btn.onclick=()=>{
          const it=matches[Number(btn.dataset.setHit)];
          if(it)jumpToSetting(it.cat,it.anchor,it.subTab||'');
        });
      }
      if(empty)empty.classList.toggle('hidden',matches.length>0);
      return;
    }
    if(hitsBox){hitsBox.classList.add('hidden');hitsBox.innerHTML='';}
    if(empty)empty.classList.add('hidden');
    if(!activeSettingsCat){
      if(quick)quick.classList.remove('hidden');
      if(menu)menu.classList.remove('hidden');
      if(priv)priv.classList.remove('hidden');
      if(subBar)subBar.classList.add('hidden');
      document.querySelectorAll('#view-settings .settings-group').forEach(grp=>{
        grp.classList.add('hidden');
      });
    }else{
      if(quick)quick.classList.add('hidden');
      if(menu)menu.classList.add('hidden');
      if(priv)priv.classList.add('hidden');
      if(subBar)subBar.classList.remove('hidden');
      if(subTitle)subTitle.textContent=SETTINGS_CAT_TITLES[activeSettingsCat]||'设置';
      document.querySelectorAll('#view-settings .settings-group').forEach(grp=>{
        grp.classList.toggle('hidden',grp.dataset.settingsCat!==activeSettingsCat);
      });
      const scroller=$('settings-scroll');
      if(scroller)scroller.scrollTop=0;
    }
  }
  function filterSettingsCmdk(){syncSettingsView();}
  if($('settings-cmdk-input'))$('settings-cmdk-input').addEventListener('input',filterSettingsCmdk);
  if($('settings-cmdk-clear'))$('settings-cmdk-clear').onclick=()=>{$('settings-cmdk-input').value='';filterSettingsCmdk();$('settings-cmdk-input').focus();};
  document.querySelectorAll('[data-open-set-cat]').forEach(btn=>btn.onclick=()=>{activeSettingsCat=btn.dataset.openSetCat||'';syncSettingsView();});
  if($('settings-sub-back'))$('settings-sub-back').onclick=()=>{activeSettingsCat='';syncSettingsView();};
  function switchTab(tab){if(busy())return;if($('view-survey'))$('view-survey').classList.add('hidden');if(!['query','history','data','sponsor','settings'].includes(tab))tab='query';if(homeChromeCollapsed||chromeAnimating){if(tab==='query')$('results-scroll').scrollTop=0;setHomeChromeCollapsed(false,true)}state.tab=tab;['query','history','data','sponsor','settings'].forEach(t=>$('view-'+t).classList.toggle('hidden',t!==tab));document.querySelectorAll('[data-tab]').forEach(el=>{const active=el.dataset.tab===tab;el.classList.toggle('active',active);if(active)el.setAttribute('aria-current','page');else el.removeAttribute('aria-current')});if(tab!=='query')$('search-input').blur();updateBackToTop();save();if(ready&&tab==='history')refreshHistory();if(tab==='data'){if(ready){refreshStats();refreshDiagnostics();}refreshDatabases();refreshCoreStatusCard();}if(tab==='sponsor')renderToolbox();if(tab==='settings'){if($('settings-cmdk-input'))$('settings-cmdk-input').value='';activeSettingsCat='';if(ready){refreshNativeSettings();send('getPermissionsStatus',[]);send('getCrashStatus',[]);}renderCustomTagsSettings();renderDetailAndTaskPrefs();syncSettingsUI();syncSettingsView();}}
  function openInputModal(opts,onConfirm){
    modalReturnFocus=document.activeElement;
    inputModalHandler=onConfirm;
    $('input-modal-title').textContent=opts&&opts.title||'输入名称';
    $('input-modal-desc').textContent=opts&&opts.desc||'';
    const field=$('input-modal-field');
    field.value=opts&&opts.value||'';
    field.placeholder=opts&&opts.placeholder||'';
    $('input-modal').classList.remove('hidden');
    setTimeout(()=>{field.focus();try{field.select()}catch(e){}},40);
  }
  function closeInputModal(){inputModalHandler=null;$('input-modal').classList.add('hidden');if(modalReturnFocus&&typeof modalReturnFocus.focus==='function'){try{modalReturnFocus.focus()}catch(e){}}modalReturnFocus=null}
  function syncNoteStatusPills(){
    document.querySelectorAll('[data-note-status]').forEach(btn=>{
      const act=String(btn.dataset.noteStatus||'')===String(noteModalStatus||'');
      btn.classList.toggle('active',act);
      btn.setAttribute('aria-pressed',String(act));
    });
  }
  let visitTagsEditing=false;
  function renderVisitTagsBar(){
    const host=$('visit-tags-bar'),ta=$('note-remark-input');
    if(!host)return;
    const list=getCustomTags().visit||[];
    const cur=String(ta&&ta.value||'');
    host.className='ts-jchip-group'+(visitTagsEditing?' editing':'');
    host.innerHTML=list.map((t,idx)=>{
      const tok='【'+t+'】';
      const act=cur.includes(tok)||cur.includes(t);
      return '<span class="ts-jchip'+(act?' active':'')+'" data-jchip-idx="'+idx+'" role="button" tabindex="0">'+esc(t)
        +'<button type="button" class="ts-jchip-x" data-jchip-del="'+idx+'" aria-label="删除 '+esc(t)+'">×</button></span>';
    }).join('')
      +(visitTagsEditing?'<button type="button" id="visit-chip-done" class="ts-jchip-done">✓ 完成</button>'
        :'<button type="button" id="visit-chip-add" class="ts-jchip-add">+ 新增</button>');
    bindJiggleChipGroup(host,{
      editing:visitTagsEditing,
      onEnterEdit:()=>{visitTagsEditing=true;renderVisitTagsBar();},
      onToggle:idx=>{
        if(!ta)return;
        const t=list[idx];
        if(!t)return;
        const tok='【'+t+'】';
        let v=String(ta.value||'');
        if(v.includes(tok)){
          v=v.split(tok).join('').replace(/；{2,}/g,'；').replace(/^[；\s]+|[；\s]+$/g,'');
        }else if(v.includes(t)){
          v=v.split(t).join('').replace(/；{2,}/g,'；').replace(/^[；\s]+|[；\s]+$/g,'');
        }else{
          v=v.trim()?tok+' '+v.trim():tok;
        }
        ta.value=v;
        renderVisitTagsBar();
        ta.focus();
      },
      onDelete:idx=>{
        const c=getCustomTags();
        if(!Array.isArray(c.visit)||c.visit.length<=1){toast('至少保留 1 个快捷短语');return;}
        const rm=c.visit[idx];
        c.visit.splice(idx,1);
        setCustomTags(c,true);
        renderVisitTagsBar();
        toast('已删除短语：'+(rm||''));
      }
    });
    if($('visit-chip-done'))$('visit-chip-done').onclick=()=>{visitTagsEditing=false;renderVisitTagsBar();};
    if($('visit-chip-add'))$('visit-chip-add').onclick=()=>openInputModal({title:'新增备注快捷短语',desc:'输入常用外勤备注短语（自动同步全班组）',placeholder:'如：表箱上锁需物业开',value:''},val=>{
      const v=String(val||'').trim().slice(0,18);if(!v)return;
      const c=getCustomTags();
      if(!c.visit.includes(v)){c.visit.push(v);setCustomTags(c,true);}
      renderVisitTagsBar();
      toast('已新增短语：'+v,{type:'success'});
    });
  }
  function openNoteModal(){
    if(!currentDetail)return;
    visitTagsEditing=false;
    modalReturnFocus=document.activeElement;
    $('note-phone-input').value=currentDetail.notePhone||'';
    $('note-remark-input').value=currentDetail.noteRemark||'';
    noteModalStatus=String(currentDetail.noteStatus||'');
    syncNoteStatusPills();
    renderVisitTagsBar();
    $('note-modal').classList.remove('hidden');
    setTimeout(()=>$('note-phone-input').focus(),40);
  }
  function closeNoteModal(){$('note-modal').classList.add('hidden');if(modalReturnFocus&&typeof modalReturnFocus.focus==='function'){try{modalReturnFocus.focus()}catch(e){}}modalReturnFocus=null}
  function openMigrateModal(){
    if(!ready||busy()||!state.databaseId)return;
    const sources=(allDatabases||[]).filter(d=>String(d.id)!==state.databaseId&&Number(d.noteCount||0)>0);
    const list=$('migrate-list');
    if(!sources.length){
      list.innerHTML='<div class="database-loading">其他数据库中暂无本地备注可迁移</div>';
    }else{
      list.innerHTML=sources.map(d=>'<button type="button" class="migrate-choice" data-migrate-src="'+esc(d.id)+'"><div><strong>'+esc(d.name)+'</strong><small>共 '+Number(d.noteCount||0)+' 条本地备注 / 备用电话</small></div><span class="database-select">迁入'+icon('chevron')+'</span></button>').join('');
      list.querySelectorAll('[data-migrate-src]').forEach(btn=>btn.onclick=()=>{
        const srcId=btn.dataset.migrateSrc;
        closeMigrateModal();
        latestMigrate=send('migrateNotes',[srcId,state.databaseId]);
      });
    }
    $('migrate-modal').classList.remove('hidden');
  }
  function closeMigrateModal(){$('migrate-modal').classList.add('hidden')}
  function jumpWithQuickFilter(patch){
    clearResultContext();boxHighlightId=null;
    state.query='';state.mode='all';
    state.advanced=Object.assign(emptyAdvanced(),patch||{});
    $('search-input').value='';
    updateFilters();updateAdvancedUI();switchTab('query');search(false);
  }
  function renderDiagnostics(d){
    const body=$('diag-body'),status=$('diag-status');
    if(!body)return;
    if(!state.databaseId){if(status)status.textContent='无数据库';body.innerHTML='<div class="database-loading">导入数据库后自动显示台账体检结果</div>';return;}
    if(!d){if(status)status.textContent='加载中';body.innerHTML='<div class="database-loading">正在统计台账分布与健康度…</div>';return;}
    if(status)status.textContent='共 '+Number(d.totalRecords||0).toLocaleString('zh-CN')+' 户';
    const noteCount=Number(d.noteCount||0),missPhone=Number(d.missingPhoneCount||0),missBox=Number(d.missingBoxPosCount||0),boxes=Number(d.distinctBoxes||0);
    const dups=Array.isArray(d.duplicatePosBoxes)?d.duplicatePosBoxes:[],areas=Array.isArray(d.topAreas)?d.topAreas:[];
    const hasOtherNotes=(allDatabases||[]).some(x=>String(x.id)!==state.databaseId&&Number(x.noteCount||0)>0);
    let html='<div class="diag-grid">'+
      '<div class="diag-metric"><strong>'+boxes.toLocaleString('zh-CN')+'</strong><small>独立表箱数</small></div>'+
      '<button type="button" class="diag-metric clickable" id="diag-noted"><strong>'+noteCount.toLocaleString('zh-CN')+'</strong><small>有本地备注（点此查看）</small></button>'+
      '<button type="button" class="diag-metric clickable" id="diag-miss-phone"><strong>'+missPhone.toLocaleString('zh-CN')+'</strong><small>缺手机号（点此筛选）</small></button>'+
      '<button type="button" class="diag-metric clickable" id="diag-miss-box"><strong>'+missBox.toLocaleString('zh-CN')+'</strong><small>缺箱内位置（点此筛选）</small></button>'+
    '</div>';
    if(dups.length){
      html+='<div class="diag-section-label">同表箱内坐标冲突（点击进宫格核查）</div><div class="diag-chips">'+dups.map(b=>'<button type="button" class="diag-chip warn" data-diag-box="'+esc(b.boxAsset)+'">'+esc(b.boxAsset)+' · '+b.conflicts+'处重位</button>').join('')+'</div>';
    }
    if(areas.length){
      html+='<div class="diag-section-label">台区用户分布（点选直接按台区查看）</div><div class="diag-chips">'+areas.map(a=>'<button type="button" class="diag-chip" data-diag-area="'+esc(a.area)+'">'+esc(a.area)+' · '+Number(a.count||0).toLocaleString('zh-CN')+'户</button>').join('')+'</div>';
    }
    html+='<button type="button" class="migrate-btn" id="open-area-stats-btn" style="margin-top:8px">查看全部台区进度看板</button>';
    if(hasOtherNotes){
      html+='<button type="button" class="migrate-btn" id="diag-migrate-btn">从旧数据库一键迁移本地备注与备用电话</button>';
    }
    body.innerHTML=html;
    $('diag-noted').onclick=()=>{if(!noteCount){toast('当前数据库暂无本地备注');return}jumpWithQuickFilter({onlyNoted:true});};
    $('diag-miss-phone').onclick=()=>{if(!missPhone){toast('所有用户均已有电话记录');return}jumpWithQuickFilter({missingPhone:true});};
    $('diag-miss-box').onclick=()=>{if(!missBox){toast('当前库表箱位置填写完整');return}jumpWithQuickFilter({missingBoxPos:true});};
    body.querySelectorAll('[data-diag-box]').forEach(btn=>btn.onclick=()=>viewBox(btn.dataset.diagBox,null));
    body.querySelectorAll('[data-diag-area]').forEach(btn=>btn.onclick=()=>{
      const areaName=btn.dataset.diagArea;
      let colIdx=fieldIndexByLabel('台区');
      if(colIdx<0)colIdx=fieldIndexByLabel('标准台区名称');
      if(colIdx>=0){
        jumpWithQuickFilter({conditions:[{i:colIdx,op:'equals',v:areaName}]});
      }else{
        clearResultContext();boxHighlightId=null;resetAdvancedState();state.query=areaName;state.mode='all';$('search-input').value=areaName;updateFilters();switchTab('query');search(false);
      }
    });
    const migBtn=$('diag-migrate-btn');
    if(migBtn)migBtn.onclick=openMigrateModal;
    const areaStatsBtn=$('open-area-stats-btn');
    if(areaStatsBtn)areaStatsBtn.onclick=openAreaStatsModal;
  }
  function renderDatabases(rows){allDatabases=Array.isArray(rows)?rows:[];$('database-total').textContent=allDatabases.length+' 份 · 独立保存';$('database-list').innerHTML=allDatabases.length?allDatabases.map((d,i)=>{const active=String(d.id)===state.databaseId,nc=Number(d.noteCount||0);return '<article class="database-card'+(active?' active':'')+'"><button class="database-main" data-database-index="'+i+'" aria-label="'+esc((active?'当前数据库：':'切换到数据库：')+d.name)+'"'+(active?' aria-current="true"':'')+'><span class="database-icon">'+icon('db')+'</span><span class="database-info"><strong>'+esc(d.name||'未命名数据库')+'</strong><small>'+Number(d.count||0).toLocaleString('zh-CN')+' 条用户记录'+(nc>0?' · '+nc+' 条备注':'')+(d.isDemo?' · 演示数据':'')+'</small></span>'+(active?'<span class="database-badge">使用中</span>':'<span class="database-select">切换'+icon('chevron')+'</span>')+'</button><div class="database-actions"><button class="database-action" data-rename-index="'+i+'" aria-label="'+esc('重命名 '+d.name)+'">'+icon('edit')+'重命名</button><button class="database-action" data-export-index="'+i+'" aria-label="'+esc('导出 '+d.name+' 为 CSV')+'">'+icon('download')+'导出 CSV</button><button class="database-action delete" data-delete-index="'+i+'" aria-label="'+esc('删除数据库 '+d.name)+'">'+icon('trash')+'删除</button></div></article>'}).join(''):'<div class="database-loading">尚无数据库，导入 CSV 或 Excel 文件即可开始使用</div>';document.querySelectorAll('[data-database-index]').forEach(el=>el.onclick=()=>{const d=allDatabases[Number(el.dataset.databaseIndex)];if(String(d.id)!==state.databaseId)switchDatabase(String(d.id))});document.querySelectorAll('[data-rename-index]').forEach(el=>el.onclick=()=>{if(!ready||busy())return;const d=allDatabases[Number(el.dataset.renameIndex)];openInputModal({title:'重命名数据库',desc:'仅修改 App 内显示名称，不影响原文件',value:d.name||'',placeholder:'输入新的数据库名称'},newName=>{latestRename=send('renameDatabase',[String(d.id),newName],{targetDatabaseId:String(d.id)})})});document.querySelectorAll('[data-export-index]').forEach(el=>el.onclick=()=>{if(busy())return;window.persistState();native('exportCsv',[String(allDatabases[Number(el.dataset.exportIndex)].id)])});document.querySelectorAll('[data-delete-index]').forEach(el=>el.onclick=()=>deleteDatabase(String(allDatabases[Number(el.dataset.deleteIndex)].id)));if(diagnosticsData&&state.tab==='data')renderDiagnostics(diagnosticsData);}
  function databaseAction(title,message){switching=true;invalidate();$('search-input').blur();$('switch-title').textContent=title;$('switch-message').textContent=message;$('switch-modal').classList.remove('hidden')}
  function switchDatabase(id){if(!ready||busy()||!id||id===state.databaseId)return;window.persistState();databaseAction('正在切换数据库','即将打开选中的资料，每份数据库和最近记录独立保存。');latestSwitch=send('switchDatabase',[id],{targetDatabaseId:id})}
  function deleteDatabase(id){if(!ready||busy()||!id)return;const d=allDatabases.find(x=>String(x.id)===String(id));const nm=d&&d.name?('“'+d.name+'”'):'该数据库';openConfirm({title:'移入回收站（7天内可还原）',desc:'将 '+nm+' 移入回收站，7 天内可在【数据】页底部随时一键还原；超过 7 天后自动彻底清理。',confirmText:'移入回收站',danger:true},()=>{window.persistState();databaseAction('正在移入回收站','资料将保留 7 天，可随时在回收站还原。');latestDelete=send('trashDatabase',[id],{deletedDatabaseId:id});})}
  function renderTrashedDatabases(rows){
    const sec=$('trash-section'),list=$('trash-list'),cnt=$('trash-count');
    if(!sec||!list)return;
    const arr=Array.isArray(rows)?rows:[];
    if(cnt)cnt.textContent=arr.length+' 份';
    sec.classList.toggle('hidden',!arr.length);
    list.innerHTML=arr.map(t=>'<div class="migrate-item"><div><strong>'+esc(t.name||'未命名数据库')+'</strong><small>'+Number(t.count||0)+' 条 · 剩余 '+Number(t.daysLeft||7)+' 天自动清理</small></div><button type="button" class="setting-action-btn" data-restore-db="'+esc(t.id)+'">还原</button></div>').join('');
    list.querySelectorAll('[data-restore-db]').forEach(btn=>btn.onclick=()=>{if(busy())return;databaseAction('正在还原数据库','即将恢复并切换到该数据库。');latestSwitch=send('restoreDatabase',[btn.dataset.restoreDb]);});
  }
  function resumeCurrentView(){if(!currentRows.length)search(false);if(state.detailId&&!currentDetail)openDetail({id:state.detailId},false);refreshHistory()}
  function queryTokens(){return String(state.query||'').trim().split(/\s+/).filter(Boolean)}
  function highlight(value){
    value=String(value==null?'':value);
    const tokens=queryTokens();
    if(!tokens.length)return esc(value);
    const lower=value.toLocaleLowerCase(),ranges=[];
    tokens.forEach(tok=>{
      const needle=tok.toLocaleLowerCase();
      if(!needle)return;
      let pos=0,hit;
      while((hit=lower.indexOf(needle,pos))>=0){ranges.push([hit,hit+needle.length]);pos=hit+needle.length;}
    });
    if(!ranges.length)return esc(value);
    ranges.sort((a,b)=>a[0]-b[0]||b[1]-a[1]);
    const merged=[];
    for(const r of ranges){
      if(!merged.length||r[0]>merged[merged.length-1][1])merged.push(r.slice());
      else if(r[1]>merged[merged.length-1][1])merged[merged.length-1][1]=r[1];
    }
    let out='',pos=0;
    for(const [s,e] of merged){
      out+=esc(value.slice(pos,s))+'<mark class="highlight">'+esc(value.slice(s,e))+'</mark>';
      pos=e;
    }
    return out+esc(value.slice(pos));
  }
  function clearResultContext(){$('app').classList.remove('box-layout');resultContext={matchType:'',boxAsset:'',totalScanned:0,matchedBoxes:[],boxAudits:[],unmatched:[]};activeBoxSummary=null;lastRequestedBoxSummaryKey='';otherDbMatches=[];$('box-context').classList.add('hidden');$('box-context-number').textContent='';$('box-context-count').textContent='';$('batch-context').classList.add('hidden');$('batch-context').innerHTML=''}
  function renderResultContext(){
    const isBox=resultContext.matchType==='box'&&resultContext.boxAsset&&total>0;
    const isBatch=resultContext.matchType==='batch';
    $('box-context').classList.toggle('hidden',!isBox);
    $('app').classList.toggle('box-layout',!!isBox);
    $('batch-context').classList.toggle('hidden',!isBatch);
    if(isBox){
      $('box-context-number').textContent=resultContext.boxAsset;
      $('box-context-count').textContent='共 '+total.toLocaleString('zh-CN')+' 块电表';
      $('results-title').textContent='表箱内电表';
      $('results-count').textContent='已显示 '+currentRows.length.toLocaleString('zh-CN')+' 块';
    }else if(isBatch){
      const unmatched=resultContext.unmatched||[],boxes=resultContext.matchedBoxes||[],audits=resultContext.boxAudits||[];
      const auditHtml=audits.length?audits.map(a=>{
        const missing=Array.isArray(a.missingMeters)?a.missingMeters:[];
        const missText=missing.length?' · 漏扫：'+missing.slice(0,4).map(m=>(m.boxRow&&m.boxColumn?m.boxRow+'行'+m.boxColumn+'列 ':'')+m.name).join('、')+(missing.length>4?' 等'+missing.length+'块':''):' · 整箱齐备 ✓';
        return '<div class="box-audit-card'+(missing.length?' has-missing':'')+'"><div><strong>表箱 '+esc(a.boxAsset)+' 核对</strong><span>应有 '+Number(a.totalInBox||0)+' · 已扫 '+Number(a.scannedCount||0)+(missing.length?' · 漏扫 '+missing.length:'')+'</span></div><div class="box-audit-miss">'+esc(missText.replace(/^\s*·\s*/,''))+'</div><button type="button" class="batch-box-chip" data-batch-box="'+esc(a.boxAsset)+'" data-audit-box="1">进宫格对表</button></div>';
      }).join(''):'';
      const boxHtml=!audits.length&&boxes.length?'<div class="batch-boxes">'+boxes.map(b=>'<button type="button" class="batch-box-chip" data-batch-box="'+esc(b.boxAsset)+'">表箱 '+esc(b.boxAsset)+' · '+Number(b.count||0)+'块</button>').join('')+'</div>':'';
      $('batch-context').innerHTML='<div class="batch-context-head"><strong>连续扫码核对 · 共扫 '+Number(resultContext.totalScanned||0)+' 个</strong><div class="batch-context-actions">'+(lastBatchCodes.length?'<button type="button" id="batch-export">导出CSV</button>':'')+'<button type="button" id="batch-rescan">继续扫码</button><button type="button" id="batch-exit">返回全部</button></div></div><div>匹配 '+total.toLocaleString('zh-CN')+' 条用户记录'+(boxes.length?'（含 '+boxes.length+' 个表箱，点下方看宫格）':'')+'</div>'+auditHtml+boxHtml+(unmatched.length?'<div class="batch-unmatched">未在当前库匹配（'+unmatched.length+'）：'+esc(unmatched.join('、'))+'</div>':'');
      $('batch-context').querySelectorAll('[data-batch-box]').forEach(btn=>btn.onclick=()=>viewBox(btn.dataset.batchBox,null));
      const bExp=$('batch-export');if(bExp)bExp.onclick=()=>{if(!ready||busy()||!state.databaseId)return;native('exportBatchScanCsv',[JSON.stringify(lastBatchCodes),state.databaseId]);};
      $('batch-rescan').onclick=()=>{if(!ready||busy())return;native('scanWithMode',[true])};
      $('batch-exit').onclick=()=>{lastBatchCodes=[];clearResultContext();search(false)};
      $('results-title').textContent='连续扫码结果';
      $('results-count').textContent='匹配 '+total.toLocaleString('zh-CN')+' 条';
    }else if(state.mode==='scan'&&state.query.trim()){
      $('results-title').textContent='扫码查询结果';
    }
  }

  function coordinateNumber(value){
    let text=String(value==null?'':value).trim().replace(/[０-９]/g,c=>String(c.charCodeAt(0)-65296));
    const numeric=/^(?:第)?([0-9]+)(?:行|列|排|层)?$/.exec(text);
    if(numeric){const n=Number(numeric[1]);return Number.isSafeInteger(n)&&n>0&&n<=10000?n:null;}
    text=text.replace(/^第/,'').replace(/[行列排层]$/,'');
    if(!text||!/^[零〇一二两三四五六七八九十百千]+$/.test(text))return null;
    const digits={'零':0,'〇':0,'一':1,'二':2,'两':2,'三':3,'四':4,'五':5,'六':6,'七':7,'八':8,'九':9},units={'十':10,'百':100,'千':1000};
    let total=0,current=0,lastUnit=10000;
    if(!/[十百千]/.test(text)){const chars=Array.from(text);if(chars.length>4)return null;total=Number(chars.map(c=>digits[c]).join(''));}
    else{for(const ch of text){if(ch in digits)current=digits[ch];else{if(units[ch]>=lastUnit)return null;total+=(current||1)*units[ch];lastUnit=units[ch];current=0;}}total+=current;}
    return total>0&&total<=10000?total:null;
  }
  function compactMeter(raw,index){const r=normalize(raw),tail=r.asset?Array.from(r.asset).slice(-5).join(''):'未填写',isTarget=boxHighlightId!=null&&String(r.id)===String(boxHighlightId);
    const hasNote=!!(raw.noteRemark||raw.notePhone),st=String(raw.noteStatus||'');
    const isAuditScanned=lastBatchCodes.length&&((r.asset&&lastBatchCodes.some(c=>c===r.asset||(c.length>=4&&r.asset.endsWith(c))))||(r.boxAsset&&lastBatchCodes.includes(r.boxAsset)));
    const auditClass=lastBatchCodes.length?(isAuditScanned?' audit-scanned':' audit-missing'):'';
    const corner=(st==='ok'?'<span class="meter-corner ok">✓</span>':st==='issue'?'<span class="meter-corner issue">!</span>':hasNote?'<span class="meter-corner note">注</span>':'');
    return '<article class="record-card meter-cell'+(isTarget?' target-meter':'')+auditClass+'"><button type="button" class="record-open" data-row="'+index+'" aria-label="查看'+esc(r.name)+'详情，户号'+esc(r.account)+'，电表尾号'+esc(tail)+'">'+(isTarget?'<span class="meter-target-tag">当前</span>':'')+corner+'<strong class="record-name">'+esc(r.name)+'</strong><span class="meter-account"><small>户号</small>'+esc(r.account||'未填写')+'</span><span class="meter-tail"><small>电表后五位</small>'+esc(tail)+'</span></button></article>';
  }
  function fmtShortAttr(author,ts){
    const parts=[];if(author)parts.push(author);
    if(ts>0){const dt=new Date(ts);parts.push((dt.getMonth()+1)+'-'+dt.getDate()+' '+String(dt.getHours()).padStart(2,'0')+':'+String(dt.getMinutes()).padStart(2,'0'));}
    return parts.join(' · ');
  }
  function boxProfileTagsHtml(bp){
    const rawTags=bp&&Array.isArray(bp.tags)?bp.tags:[];
    if(!rawTags.length)return '';
    const custom=getCustomTags();
    const mountSet=new Set(custom.mount||[]);
    const toolSet=new Set(custom.tool||[]);
    return '<div class="box-shared-tags">'+rawTags.map(t=>{
      const s=String(t||'').trim();if(!s)return '';
      const isMount=mountSet.has(s)&&!toolSet.has(s);
      return '<span class="'+(isMount?'box-mount-tag':'box-warn-tag')+'">'+esc(s)+'</span>';
    }).join('')+'</div>';
  }
  function buildDualPhotoCardHtml(key,meta,title,emptySub,emptyIco){
    const sha=(meta&&meta.sha1)?String(meta.sha1):'';
    const url=sha?('https://tongshi.local/box-photo?box='+encodeURIComponent(key)+'&v='+encodeURIComponent(sha)):'';
    const attr=meta?fmtShortAttr(meta.author||'',Number(meta.updatedAt||0)):'';
    if(url){
      return '<div class="dp-card">'
        +'<img class="dp-card-img" src="'+url+'" data-open-box-photo="'+esc(key)+'" data-box-photo-title="'+esc(title)+'" data-box-photo-meta="'+esc(attr||'已同步班组')+'" alt="'+esc(title)+'">'
        +'<div class="dp-card-bar"><span>'+esc(title)+'</span><button type="button" class="dp-card-retake" data-cap-box-photo="'+esc(key)+'">重拍</button></div>'
        +'</div>';
    }
    return '<div class="dp-card empty">'
      +'<span class="dp-empty-ico">'+icon(emptyIco==='street'?'map':(emptyIco==='box'?'box':'camera'))+'</span>'
      +'<span class="dp-empty-title">'+esc(title)+'</span>'
      +'<span class="dp-empty-sub">'+esc(emptySub)+'</span>'
      +'<div class="dp-empty-btns">'
      +'<button type="button" class="dp-mini-btn pri" data-cap-box-photo="'+esc(key)+'">拍照</button>'
      +'<button type="button" class="dp-mini-btn" data-pick-box-photo="'+esc(key)+'">选图</button>'
      +'</div></div>';
  }
  function buildBoxSharedCardHtml(boxKey,bp,bph,title,sph){
    if(!boxKey)return '';
    const tagsHtml=boxProfileTagsHtml(bp);
    const note=bp&&bp.note?String(bp.note).trim():'';
    const bpAttr=bp?fmtShortAttr(bp.author||'',Number(bp.updatedAt||0)):'';
    const dualPhotos='<div class="dual-photo-grid">'
      +buildDualPhotoCardHtml(boxKey,bph,'表箱近景照','拍表箱外观/挂锁','box')
      +buildDualPhotoCardHtml(boxKey+':street',sph,'街道远景照','拍路口/门牌认路','street')
      +'</div>';
    const emptyHtml=(!tagsHtml&&!note)?'<div class="box-loc-note">记录“需带梯子/挂锁/方位口诀”并拍齐表箱+街道双图，同箱所有户互通，找表不跑冤枉路。</div>':'';
    return '<section class="box-shared-card" data-box-card="'+esc(boxKey)+'">'
      +'<div class="box-shared-head"><strong>'+esc(title||'表箱共享档案（同箱互通）')+(bpAttr?' <small>（'+esc(bpAttr)+'）</small>':'')+'</strong>'
      +'<div class="box-shared-actions">'
      +'<button type="button" class="field-edit-btn" data-edit-box-profile="'+esc(boxKey)+'">'+(bp?'编辑档案':'+ 档案标签')+'</button>'
      +'</div></div>'
      +tagsHtml
      +(note?'<div class="box-shared-note">'+esc(note)+'</div>':'')
      +dualPhotos
      +emptyHtml
      +'</section>';
  }
  function bindBoxSharedCardEvents(rootEl,getProfileFn){
    if(!rootEl)return;
    rootEl.querySelectorAll('[data-edit-box-profile]').forEach(btn=>btn.onclick=()=>{
      const k=btn.dataset.editBoxProfile;if(!k)return;
      openBoxProfileModal(k,getProfileFn(k));
    });
    rootEl.querySelectorAll('[data-cap-box-photo]').forEach(btn=>btn.onclick=()=>{
      const k=btn.dataset.capBoxPhoto;if(!k)return;
      native('captureBoxPhoto',[k,true]);
    });
    rootEl.querySelectorAll('[data-pick-box-photo]').forEach(btn=>btn.onclick=()=>{
      const k=btn.dataset.pickBoxPhoto;if(!k)return;
      native('captureBoxPhoto',[k,false]);
    });
    rootEl.querySelectorAll('[data-open-box-photo]').forEach(img=>img.onclick=()=>{
      activeBoxPhotoKey=img.dataset.openBoxPhoto||'';
      const lg=$('box-photo-large'),mt=$('box-photo-meta-text');
      if(lg)lg.src=img.src;
      const tLabel=img.dataset.boxPhotoTitle||'表箱位置环境实景照';
      if(mt)mt.textContent=tLabel+'（'+(img.dataset.boxPhotoMeta||'已压缩同步班组')+'）';
      if($('box-photo-overlay'))$('box-photo-overlay').classList.remove('hidden');
    });
  }
  function renderBoxSharedBanner(){
    const host=$('box-grid-shared-host');
    if(!host)return;
    const boxKey=resultContext.boxAsset||'';
    if(!boxKey){host.innerHTML='';return;}
    const sum=(activeBoxSummary&&String(activeBoxSummary.boxAsset||'').toLowerCase()===boxKey.toLowerCase())?activeBoxSummary:null;
    const fp=sum&&sum.scanFootprint?sum.scanFootprint:null;
    const loc=sum&&sum.boxLocation?sum.boxLocation:null;
    const fpLines=[];
    if(loc){
      fpLines.push('📍 已建表箱坐标：'+Number(loc.lat).toFixed(5)+', '+Number(loc.lng).toFixed(5)+(loc.label?' · '+esc(loc.label):'')+(fmtShortAttr(loc.author||'',Number(loc.updatedAt||0))?'（'+esc(fmtShortAttr(loc.author||'',Number(loc.updatedAt||0)))+'）':''));
    }
    if(fp&&Number(fp.boxScannedAt||0)>0){
      fpLines.push('👣 最近现场扫码核实：'+esc(fmtShortAttr(fp.boxAuthor||'同事',Number(fp.boxScannedAt))));
    }
    const strip=fpLines.length?'<div class="footprint-strip">'+fpLines.map(x=>'<div>'+x+'</div>').join('')+'</div>':'';
    host.innerHTML=strip+buildBoxSharedCardHtml(boxKey,sum&&sum.boxProfile||null,sum&&sum.boxPhotoMeta||null,'表箱共享档案（同箱互通）',sum&&sum.streetPhotoMeta||null);
    bindBoxSharedCardEvents(host,()=>sum&&sum.boxProfile||null);
  }
  function renderBoxGrid(){
    const known=[],unknown=[],groups=new Map();let maxRow=0,maxCol=0;
    currentRows.forEach((raw,index)=>{const r=normalize(raw),row=coordinateNumber(r.boxRow),col=coordinateNumber(r.boxColumn);const entry={raw,index,row,col};if(row===null||col===null){unknown.push(entry);return;}known.push(entry);maxRow=Math.max(maxRow,row);maxCol=Math.max(maxCol,col);const key=row+':'+col;if(!groups.has(key))groups.set(key,[]);groups.get(key).push(entry);});
    const complete=!more&&!loading,spatial=maxRow>0&&maxCol>0&&maxRow<=24&&maxCol<=12&&maxRow*maxCol<=144;
    let html='<div id="box-grid-shared-host"></div><section class="cabinet-board"><div class="cabinet-heading"><strong>箱内电表位置</strong><div class="cabinet-tools">'+(spatial?'<button type="button" id="box-flip-rows" class="cabinet-tool-btn">'+(state.boxFlipRows?'行序：下→上':'行序：上→下')+'</button>':'')+'<span>'+(complete?'共 '+total+' 块':'已载入 '+currentRows.length+' / '+total+' 块')+'</span></div></div>';
    if(known.length){
      const cols=spatial?maxCol:2,density=Math.min(cols,4);let cells='';
      function slot(entries,row,col){return '<div class="cabinet-cell'+(entries&&entries.length>1?' duplicate':'')+'" data-position="'+row+'-'+col+'">'+(entries&&entries.length?entries.map(e=>compactMeter(e.raw,e.index)).join(''):'<div class="meter-empty">'+(complete?'未录入':'尚未载入')+'</div>')+(entries&&entries.length>1?'<span class="duplicate-note">同位置 '+entries.length+' 条资料</span>':'')+'<div class="meter-coordinate">'+row+'行 '+col+'列</div></div>';}
      if(spatial){
        const rStart=state.boxFlipRows?maxRow:1,rEnd=state.boxFlipRows?0:maxRow+1,rStep=state.boxFlipRows?-1:1;
        for(let row=rStart;row!==rEnd;row+=rStep)for(let col=1;col<=maxCol;col++)cells+=slot(groups.get(row+':'+col),row,col);
      }
      else{known.sort((a,b)=>a.row-b.row||a.col-b.col||a.index-b.index);const seen=new Set();for(const e of known){const key=e.row+':'+e.col;if(!seen.has(key)){seen.add(key);cells+=slot(groups.get(key),e.row,e.col);}}}
      const rulerHtml=spatial?'<div class="cabinet-col-rulers" style="grid-template-columns:repeat('+cols+',minmax(0,1fr));'+(cols>4?'min-width:'+(cols*88+(cols-1)*7)+'px;':'')+'">'+Array.from({length:cols},(_,i)=>'<span>第'+(i+1)+'列</span>').join('')+'</div>':'';
      html+='<div class="cabinet-scroll">'+rulerHtml+'<div class="cabinet-grid" data-density="'+density+'" style="grid-template-columns:repeat('+cols+',minmax(0,1fr));'+(cols>4?'min-width:'+(cols*88+(cols-1)*7)+'px;':'')+'">'+cells+'</div></div>';
      if(!spatial)html+='<p class="cabinet-note">位置跨度较大，已按行、列顺序紧凑显示。每格位置以文字为准。</p>';
      else if(cols>4)html+='<p class="cabinet-note">表箱列数较多，可左右滑动查看。</p>';
      if(spatial&&groups.size<maxRow*maxCol)html+='<p class="cabinet-note">“未录入”仅表示当前数据库没有该位置的资料。</p>';
    }
    if(unknown.length){html+='<div class="cabinet-other-title">'+(known.length?'其他电表 · ':'')+'位置未填写或无法定位（'+unknown.length+'）</div><div class="cabinet-grid" data-density="2" style="grid-template-columns:repeat(2,minmax(0,1fr))">'+unknown.map(e=>'<div class="cabinet-cell">'+compactMeter(e.raw,e.index)+'<div class="meter-coordinate">'+esc([e.raw.boxRow?'行：'+e.raw.boxRow:'',e.raw.boxColumn?'列：'+e.raw.boxColumn:''].filter(Boolean).join(' · ')||'行列未填写')+'</div></div>').join('')+'</div>';}
    if(more)html+='<button id="load-more" class="load-more">'+(loading?'<span class="spinner"></span>正在加载全部电表':'加载其余电表')+'</button>';
    html+='</section>'+(complete?'<div class="list-end">已显示全部箱内电表 · 点击任意电表查看详情</div>':'');
    $('results').innerHTML=html;document.querySelectorAll('[data-row]').forEach(el=>el.onclick=()=>openDetail(currentRows[Number(el.dataset.row)],true));
    const flipBtn=$('box-flip-rows');if(flipBtn)flipBtn.onclick=()=>{state.boxFlipRows=!state.boxFlipRows;state.boxFlipRowsUserSet=true;save();renderBoxGrid();};
    const next=$('load-more');if(next){next.disabled=loading;next.onclick=()=>search(true);}
    if(resultContext.boxAsset&&ready){
      renderBoxSharedBanner();
      if(lastRequestedBoxSummaryKey!==resultContext.boxAsset){
        lastRequestedBoxSummaryKey=resultContext.boxAsset;
        send('getBoxSharedSummary',[resultContext.boxAsset]);
      }
    }
    if(boxHighlightId!=null&&!boxHighlightScrolled){const hit=$('results').querySelector('.target-meter');if(hit){boxHighlightScrolled=true;requestAnimationFrame(()=>{try{hit.scrollIntoView({block:'center',inline:'center',behavior:'smooth'})}catch(e){}})}}
  }
  function viewBox(box,highlightId){if(!ready||busy()||!state.databaseId||!box)return;closeDetail();invalidate();resetAdvancedState();boxHighlightId=highlightId==null?null:highlightId;boxHighlightScrolled=false;state.query=String(box);state.mode='boxExact';state.scroll=0;restoreScroll=null;$('search-input').value=state.query;updateFilters();switchTab('query');remember(state.query,'boxExact',0);search(false);}

  function renderAssetSplitHtml(rawVal,useHl){
    const s=String(rawVal==null?'':rawVal).trim();
    if(!s)return '<span class="asset-prefix">未填写</span>';
    const fmt=useHl?highlight:esc;
    if(s.length>=8){
      const pre=s.slice(0,-5),tail=s.slice(-5);
      return '<span class="asset-prefix">'+fmt(pre)+'</span><span class="asset-tail">'+fmt(tail)+'</span>';
    }
    return fmt(s);
  }
  function renderRows(){
    if(!currentRows.length&&(homeChromeCollapsed||chromeAnimating))setHomeChromeCollapsed(false,true);
    $('results').classList.toggle('no-database',!state.databaseId);
    const hasQuery=!!state.query.trim(),hasConds=effectiveAdvancedConditions(false).length>0,isBatch=resultContext.matchType==='batch';
    $('results-title').textContent=isBatch?'连续扫码结果':hasConds?'筛选结果':hasQuery?'查询结果':'全部用户';
    $('results-count').textContent=isBatch?'匹配 '+total.toLocaleString('zh-CN')+' 条':hasQuery?'找到 '+total.toLocaleString('zh-CN')+' 条':hasConds?'筛选出 '+total.toLocaleString('zh-CN')+' 条':'共 '+total.toLocaleString('zh-CN')+' 户';
    renderResultContext();updateCompactSummary();updateAdvancedUI();updateBackToTop();
    if(!currentRows.length){
      if(isBatch){
        $('results').innerHTML='<div class="empty"><div class="empty-icon">'+icon('scan')+'</div><h3>连续扫码未匹配到记录</h3><p>已扫描 '+Number(resultContext.totalScanned||0)+' 个条码，当前数据库均未命中。</p></div>';
      }else if(state.query.trim()){
        const canSwitchAll=state.mode!=='all'||!((state.advanced&&state.advanced.allFields)||state.defaultAllFields);
        const canClearAdv=effectiveAdvancedConditions(false).length>0;
        const escapeBtns='<div class="empty-actions">'
          +(canSwitchAll?'<button type="button" class="empty-escape-btn" id="empty-switch-all">用全表字段重搜</button>':'')
          +(canClearAdv?'<button type="button" class="empty-escape-btn" id="empty-clear-adv">清除高级筛选</button>':'')
          +(state.mode==='scan'?'<button type="button" class="empty-escape-btn" id="empty-copy-scan">复制刚扫条码</button>':'')
          +'</div>';
        $('results').innerHTML='<div class="empty"><div class="empty-icon">'+icon('search')+'</div><h3>'+(state.mode==='scan'?'当前数据库未找到此电表或表箱':'没有找到匹配用户')+'</h3><p>'+(state.mode==='scan'?'请检查条形码和当前数据库。<br>也可手动输入户号、户名或资产号查询。':'检查输入是否正确，或试试拼音首字母（如 zjg）与后几位。')+'</p>'+escapeBtns+'<div id="other-db-results" class="other-db-results hidden"></div></div>';
        const sw=$('empty-switch-all');if(sw)sw.onclick=()=>{state.mode='all';state.advanced.allFields=true;updateFilters();updateAdvancedUI();search(false);};
        const ca=$('empty-clear-adv');if(ca)ca.onclick=()=>clearAdvanced();
        const cs=$('empty-copy-scan');if(cs)cs.onclick=()=>copy(state.query.trim(),'条码已复制');
        if((allDatabases||[]).length>1&&state.query.trim().length>=2){const oq=state.query.trim(),om=state.mode,odb=state.databaseId;setTimeout(()=>{if(state.query.trim()===oq&&state.mode===om&&state.databaseId===odb&&!currentRows.length)latestOtherDb=send('searchOtherDatabases',[oq,om,odb]);},450);}
      }else{
        $('results').innerHTML='<div class="empty"><div class="empty-icon">'+icon('db')+'</div><h3>准备好你的用户数据库</h3><p>导入 CSV 或 Excel (.xlsx) 文件，<br>就能随时查询用户、电表和表箱。</p><button class="empty-action" id="empty-import">导入 CSV / Excel 文件</button></div>';
        let b=$('empty-import');if(b)b.onclick=()=>native('importCsv');
      }
      return;
    }
    if(resultContext.matchType==='box'&&resultContext.boxAsset){renderBoxGrid();return;}
    const dupBanner=(state.mode==='scan'&&resultContext.matchType==='asset'&&total>1)?'<div class="dup-scan-banner">检测到重复电表资产号（共 '+total+' 条，可能为换表历史或一户多表），请逐条点选核对。</div>':'';
    $('results').innerHTML=dupBanner+currentRows.map((raw,index)=>{
      const r=normalize(raw);
      const catBadges=renderTagChipsHtml(raw.tags,!!raw.hasGps,raw.voltage||'',raw,index);
      const matched=Array.isArray(raw.matchedFields)&&raw.matchedFields.length?'<div class="record-matched"><strong>命中</strong><span>'+raw.matchedFields.map(f=>esc(f.label)+'：'+highlight(f.value)).join(' · ')+'</span></div>':'';
      const statusHtml=statusBadgeHtml(raw.noteStatus||'');
      const noteBadge=(raw.noteRemark||raw.notePhone)?'<div class="record-note-badge"><strong>备注</strong><span>'+[raw.notePhone?highlight(raw.notePhone):'',raw.noteRemark?highlight(raw.noteRemark):''].filter(Boolean).join(' · ')+'</span></div>':'';
      const posPill=r.boxAsset?'<span class="record-pos-pill'+(positionMissing(r)?' missing':'')+'">'+esc(boxPosition(r))+'</span>':'';
      return '<article class="record-card'+(r.boxAsset?' has-box':'')+(r.account?' has-account':'')+'">'
        +'<div class="record-open" role="button" tabindex="0" data-row="'+index+'" aria-label="查看'+esc(r.name)+'详情">'
        +'<div class="record-head">'
        +'<div class="record-name-block"><span class="record-name">'+highlight(r.name)+'</span>'+statusHtml+'</div>'
        +'<div class="record-head-actions">'+(r.account?'<button type="button" class="quick-copy-btn" data-copy-account="'+index+'" aria-label="复制户号 '+esc(r.account)+'">复制户号</button>':'')+'</div>'
        +'</div>'
        +catBadges
        +'<div class="record-data-grid">'
        +'<div class="record-data-row"><span class="record-data-k">户号</span><span class="record-data-v acct">'+highlight(r.account||'未填写')+'</span></div>'
        +'<div class="record-data-row"><span class="record-data-k">电表</span><span class="record-data-v">'+renderAssetSplitHtml(r.asset,true)+'</span></div>'
        +'</div>'
        +'<div class="record-foot"><div class="area">'+icon('pin')+'<span>'+(r.area&&r.area!=='#N/A'?highlight(r.area):'暂无台区信息')+'</span></div>'+posPill+'</div>'
        +(r.boxAsset?'<div class="record-box"><small>表箱</small><span>'+highlight(r.boxAsset)+'</span></div>':'')
        +matched+noteBadge
        +'</div>'
        +(r.phone?'<div class="record-contact"><span class="contact-number">'+icon('phone')+esc(r.phone)+'</span><button type="button" class="dial-button" data-dial="'+index+'" aria-label="拨号给'+esc(r.name)+'，'+esc(r.phone)+'">'+icon('phone')+'拨号</button></div>':'')
        +'</article>';
    }).join('')+(more?'<button id="load-more" class="load-more">'+(loading?'<span class="spinner"></span>正在加载':'继续显示更多用户')+'</button>':'<div class="list-end">'+(total>4?'已显示全部结果 · ':'')+'数据仅保存在本机</div>');
    document.querySelectorAll('[data-home-task-row]').forEach(el=>{
      const openHomeTask=e=>{e.stopPropagation();e.preventDefault();const raw=currentRows[Number(el.dataset.homeTaskRow)];if(raw)openTaskAddModal(raw);};
      el.onclick=openHomeTask;
      el.onkeydown=e=>{if(e.key==='Enter'||e.key===' ')openHomeTask(e);};
    });
    document.querySelectorAll('[data-row]').forEach(el=>{
      el.onclick=e=>{if(e.target&&e.target.closest&&e.target.closest('button,[data-home-task-row]'))return;openDetail(currentRows[Number(el.dataset.row)],true);};
      el.onkeydown=e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();openDetail(currentRows[Number(el.dataset.row)],true);}};
    });
    document.querySelectorAll('[data-copy-account]').forEach(el=>el.onclick=e=>{e.stopPropagation();if(state.query.trim())pushRecentQuery(state.query,state.mode);copy(normalize(currentRows[Number(el.dataset.copyAccount)]).account,'户号已复制')});
    document.querySelectorAll('[data-dial]').forEach(el=>el.onclick=()=>{if(state.query.trim())pushRecentQuery(state.query,state.mode);dial(normalize(currentRows[Number(el.dataset.dial)]).phone)});
    let b=$('load-more');if(b){b.disabled=loading;b.onclick=()=>search(true)}
  }
  function currentSearchAdvancedKey(q){const conds=effectiveAdvancedConditions(false),hasAdv=conds.length>0||!!(state.advanced&&state.advanced.allFields),useAll=state.mode==='all'&&!!((state.advanced&&state.advanced.allFields)||(q&&state.defaultAllFields));return (hasAdv||useAll)?JSON.stringify({conds,useAll}):''}
  function search(append){if(!ready||busy())return;if(!state.databaseId){clearResultContext();boxHighlightId=null;currentRows=[];total=0;more=false;loading=false;state.query='';$('search-input').value='';updateFilters();renderRows();return;}if(append&&(!more||loading))return;if(!append){setHomeChromeCollapsed(false,true);if(state.mode!=='boxExact')boxHighlightId=null;}clearTimeout(timer);clearTimeout(spinnerTimer);loading=true;const query=state.query.trim();const offset=append?currentRows.length:0;if(!append){if(restoreScroll===null)$('results-scroll').scrollTop=0;updateBackToTop();if(!ready){$('results').innerHTML='<div class="loading"><span class="spinner"></span>正在查询</div>';$('results-count').textContent='';}else{spinnerTimer=setTimeout(()=>{if(loading){clearResultContext();$('results').innerHTML='<div class="loading"><span class="spinner"></span>正在查询</div>';$('results-count').textContent='';}},380);}}else renderRows();const conds=effectiveAdvancedConditions(false),advKey=currentSearchAdvancedKey(query),useAll=state.mode==='all'&&!!((state.advanced&&state.advanced.allFields)||(query&&state.defaultAllFields));const meta={query,mode:state.mode,append:!!append,advanced:advKey};latestSearch=advKey?send('searchAdvanced',[query,state.mode,60,offset,JSON.stringify(conds),useAll,state.databaseId],meta):send('search',[query,state.mode,60,offset,state.databaseId],meta);}
  function queueSearch(){if(state.mode==='scan')state.mode='all';if(state.mode==='boxExact')state.mode='box';boxHighlightId=null;clearTimeout(timer);clearTimeout(recentSettleTimer);restoreScroll=null;state.scroll=0;updateFilters();save();timer=setTimeout(()=>search(false),isComposing?120:16)}
  function remember(q,mode,id){if(ready&&!busy()&&state.databaseId&&q.trim()){pushRecentQuery(q,mode);native('recordHistory',[q.trim(),mode,Number(id)||0,state.databaseId])}}
  function submit(){clearTimeout(timer);if(state.query.trim())remember(state.query,state.mode,0);searchInputFocused=false;$('search-input').blur();renderQuickHistoryBar();search(false)}
  function openDetail(raw,record){if(!ready||busy()||!state.databaseId)return;const r=normalize(raw);if(r.id==null)return;dialNudgeActive=false;detailEditMode=false;syncDetailEditToggle();activeFieldEdit=null;state.detailId=r.id;save();$('search-input').blur();$('detail').classList.remove('hidden');updateBackToTop();$('detail-content').innerHTML='<div class="loading"><span class="spinner"></span>正在打开用户资料</div>';$('copy-brief').disabled=true;if($('copy-verify-summary'))$('copy-verify-summary').disabled=true;$('copy-all').disabled=true;latestDetail=send('getDetail',[Number(r.id),state.databaseId],{recordId:r.id});if(record){let mode=state.query.trim()?state.mode:r.account?'account':'name';remember(state.query.trim()||r.account||r.name,mode,r.id)}}
  function closeDetail(){if(busy())return;$('detail').classList.add('hidden');dialNudgeActive=false;detailEditMode=false;syncDetailEditToggle();activeFieldEdit=null;state.detailId=null;currentDetail=null;latestDetail='';updateBackToTop();save()}
  function detailFields(raw){let f=raw.fields;if(Array.isArray(f))return f.map(item=>({index:item&&item.index!=null&&Number.isFinite(Number(item.index))?Number(item.index):null,label:String(item.label||item.name||item.key||''),value:String(item.value==null?'':item.value)}));if(f&&typeof f==='object')return Object.keys(f).map(k=>({index:null,label:k,value:String(f[k]==null?'':f[k])}));return Object.keys(raw).filter(k=>!['id','_id','databaseId','name','account','area','asset','boxAsset','boxRow','boxColumn','phone','fields','fieldOverrides','boxProfile','boxPhotoMeta','scanFootprint','boxLocation','altLocations','photos'].includes(k)).map(k=>({index:null,label:k,value:String(raw[k]==null?'':raw[k])}))}
  function samePhoneField(f,number){return ['手机号码','手机号','联系电话','电话号码','手机','电话','用户电话','用户手机','联系电话1','联系方式','phone','mobile','tel'].includes(f.label.toLowerCase())&&f.value.replace(/[\s()（）-]/g,'')===number}
  function normalizedLabel(value){return String(value||'').replace(/[\s\u3000\uFEFF_]/g,'').replace(/[（(]\d+[）)]$/,'').toLowerCase()}
  function detailFieldValue(fields,names){
    const wanted=names.map(normalizedLabel);
    for(const label of wanted){
      const found=fields.find(f=>normalizedLabel(f.label)===label);
      if(found){const value=String(found.value==null?'':found.value).trim();if(value&&value!=='#N/A')return value}
    }
    return '';
  }
  function briefPhone(fields,r){
    if(r.phone)return r.phone;
    const raw=detailFieldValue(fields,['手机号码','手机号','联系电话','电话号码','手机','电话','联系方式','phone','mobile','tel']);
    const digits=raw.replace(/[\s()（）-]/g,'');
    return phoneNumber(digits)?digits:raw;
  }
  function briefCopyText(){
    if(!currentDetail)return '';
    const r=normalize(currentDetail),fields=detailFields(currentDetail);
    const name=String(r.name||'').trim()&&r.name!=='未填写户名'?r.name:detailFieldValue(fields,['户名','用户名称','客户名称','客户姓名','用户姓名','标准户名','name']);
    const account=String(r.account||'').trim()||detailFieldValue(fields,['户号','用户编号','客户编号','客户号','用户号','电力户号','custNo']);
    const area=detailFieldValue(fields,['标准台区名称','标准台区','台区名称','台区','供电台区','area','station'])||(r.area&&r.area!=='#N/A'?String(r.area).trim():'');
    const phone=briefPhone(fields,r);
    return ['户名：'+(name||'—'),'户号：'+(account||'—'),'标准台区名称：'+(area||'—'),'手机号：'+(phone||'—')].join('\n');
  }
  function verifySummaryCopyText(){
    if(!currentDetail)return '';
    const r=normalize(currentDetail),fields=detailFields(currentDetail);
    const area=detailFieldValue(fields,['标准台区名称','标准台区','台区名称','台区','供电台区','area','station'])||(r.area&&r.area!=='#N/A'?String(r.area).trim():'');
    const addr=detailFieldValue(fields,['地址','用电地址','用户地址','安装地址','详细地址','addr','address']);
    const tail=r.asset?Array.from(r.asset).slice(-5).join(''):'';
    const stText=statusLabelText(currentDetail.noteStatus||'');
    const remark=String(currentDetail.noteRemark||'').trim();
    const boxLoc=currentDetail.boxLocation&&typeof currentDetail.boxLocation==='object'?currentDetail.boxLocation:null;
    const now=new Date(),ts=now.getFullYear()+'-'+String(now.getMonth()+1).padStart(2,'0')+'-'+String(now.getDate()).padStart(2,'0')+' '+String(now.getHours()).padStart(2,'0')+':'+String(now.getMinutes()).padStart(2,'0');
    const lines=['【现场核查摘要】'];
    lines.push('户名：'+(r.name||'—')+' | 户号：'+(r.account||'—'));
    lines.push('电表：'+(r.asset||'—')+(tail?'（尾号 '+tail+'）':''));
    if(r.boxAsset)lines.push('表箱：'+r.boxAsset+' · '+boxPosition(r));
    lines.push('台区：'+(area||'—')+(addr?' / '+addr:''));
    if(r.phone)lines.push('电话：'+r.phone+(currentDetail.notePhone?'（备用 '+currentDetail.notePhone+'）':''));
    else if(currentDetail.notePhone)lines.push('备用电话：'+currentDetail.notePhone);
    lines.push('状态：'+(stText||'未标记')+(remark?' | 备注：'+remark:''));
    if(boxLoc)lines.push('位置：'+Number(boxLoc.lat).toFixed(5)+','+Number(boxLoc.lng).toFixed(5)+(boxLoc.label?'（'+boxLoc.label+'）':''));
    lines.push('时间：'+ts);
    return lines.join('\n');
  }
  const PRIMARY_DETAIL_ALIASES=['户名','用户名称','客户名称','客户姓名','用户姓名','标准户名','户号','用户编号','客户编号','客户号','用户号','电力户号','资产号','电表资产号','电能表资产号','表箱资产号','电表箱资产号','表箱号','name','account','asset','boxasset','customername','customerno','assetno','boxassetno'];
  function renderDetail(raw){
    currentDetail=raw;
    const r=normalize(raw),fields=detailFields(raw),boxCount=Math.max(0,Number(raw.boxMeterCount)||0);
    const ovs=(raw.fieldOverrides&&typeof raw.fieldOverrides==='object')?raw.fieldOverrides:{};
    const edTag=k=>ovs[k]?'<span class="field-edited-tag">已修订</span>':'';
    const edPosTag=()=>(ovs.boxRow||ovs.boxColumn)?'<span class="field-edited-tag">已修订</span>':'';
    const edBtn=(colKey,label,val)=>detailEditMode?'<button type="button" class="field-edit-btn" data-edit-field="'+esc(colKey)+'" data-edit-label="'+esc(label)+'" data-edit-val="'+esc(val==null?'':val)+'">修改</button>':'';
    const profileArea=detailFieldValue(fields,['标准台区名称','标准台区','台区名称','台区','供电台区','area','station'])||(r.area&&r.area!=='#N/A'?String(r.area).trim():'');
    const seenPrimary=new Set();
    let additional=fields.filter(f=>{
      const norm=normalizedLabel(f.label),val=String(f.value==null?'':f.value).trim();
      if(!val&&/^未命名列\s*\d+$/.test(f.label))return false;
      if(PRIMARY_DETAIL_ALIASES.includes(norm)){
        if(!val||!cleanCellVal(val))return false;
        const matchesPrimary=[r.name,r.account,r.asset,r.boxAsset].some(p=>String(p||'').trim()===val);
        if(matchesPrimary||seenPrimary.has(norm+':'+val))return false;
        seenPrimary.add(norm+':'+val);
        return true;
      }
      if(r.phone&&samePhoneField(f,r.phone))return false;
      return true;
    });
    if(r.area&&!additional.some(f=>['台区','台区名称','area'].includes(f.label)))additional.unshift({index:null,label:'台区',value:r.area});
    const phonesList=Array.isArray(raw.phones)?raw.phones.filter(Boolean):[];
    const extraPhones=phonesList.filter(p=>p!==r.phone);
    const extraPhonesHtml=extraPhones.length?'<div class="extra-phones">'+extraPhones.map(p=>'<button type="button" class="extra-phone-chip" data-extra-dial="'+esc(p)+'">'+icon('phone')+'拨打 '+esc(p)+'</button>').join('')+'</div>':'';
    const notePhone=String(raw.notePhone||'').trim(),noteRemark=String(raw.noteRemark||'').trim(),noteStatus=String(raw.noteStatus||'').trim(),hasNote=!!(notePhone||noteRemark||noteStatus);
    const noteStatusTag=statusBadgeHtml(noteStatus);
    const favBtn=$('detail-fav-btn');
    if(favBtn){const isFav=!!raw.isFavorite;favBtn.classList.toggle('active',isFav);favBtn.setAttribute('aria-pressed',String(isFav));favBtn.onclick=()=>send('toggleFavorite',[Number(r.id),state.databaseId]);}
    syncDetailEditToggle();
    const validNotePhone=phoneNumber(notePhone.replace(/[\s()（）-]/g,''));
    const nudgeHtml=dialNudgeActive?'<div class="dial-nudge">刚拨打过电话？可顺手点右上角按钮补充备用号或现场备注</div>':'';
    const fmtAttr=(author,ts)=>{const s=fmtShortAttr(author,ts);return s?('（'+s+'）'):'';};
    const noteAuthorHtml=fmtAttr(raw.noteAuthor||'',Number(raw.noteUpdatedAt||0));
    const noteHtml='<section class="detail-note-card"><div class="detail-note-head"><strong>本地备注与巡检状态</strong><button type="button" class="detail-note-edit" id="edit-note-btn">'+(hasNote?'编辑':'+ 添加备注')+'</button></div>'+nudgeHtml+(hasNote?'<div class="detail-note-body">'+(noteStatusTag?'<div>巡检状态：'+noteStatusTag+(noteAuthorHtml?' <small class="detail-note-meta">'+esc(noteAuthorHtml)+'</small>':'')+'</div>':(noteAuthorHtml?'<div class="detail-note-meta">记录人：'+esc(noteAuthorHtml)+'</div>':''))+(notePhone?'<div class="detail-note-phone-row"><span>备用电话：<strong>'+esc(notePhone)+'</strong></span>'+(validNotePhone?'<button type="button" class="dial-button" id="dial-note-phone">'+icon('phone')+'拨号</button>':'')+'</div>':'')+(noteRemark?'<div>备注：'+esc(noteRemark)+'</div>':'')+'</div>':'<div class="detail-note-empty">暂无本地备注，外勤修订电话或巡检打标可随手记在这里（导出 CSV 时自动包含）</div>')+'</section>';
    const boxLoc=raw.boxLocation&&typeof raw.boxLocation==='object'?raw.boxLocation:null;
    const fp=raw.scanFootprint&&typeof raw.scanFootprint==='object'?raw.scanFootprint:null;
    const fpLines=[];
    if(boxLoc){
      fpLines.push('已建'+(r.boxAsset?'表箱':'电表')+' GPS 位置'+(boxLoc.label?' · '+esc(boxLoc.label):'')+esc(fmtAttr(boxLoc.author||'',Number(boxLoc.updatedAt||0))));
    }
    if(fp){
      const mAt=Number(fp.meterScannedAt||0),bAt=Number(fp.boxScannedAt||0);
      if(mAt>=bAt&&mAt>0)fpLines.push('最近现场扫码核实：'+esc(fmtShortAttr(fp.meterAuthor||'同事',mAt))+'（电表）');
      else if(bAt>0)fpLines.push('最近现场扫码核实：'+esc(fmtShortAttr(fp.boxAuthor||'同事',bAt))+'（表箱）');
    }
    const footprintHtml=fpLines.length?'<div class="footprint-strip">'+fpLines.map(x=>'<div>'+x+'</div>').join('')+'</div>':'';
    const addrText=detailFieldValue(fields,['地址','用电地址','用户地址','安装地址','详细地址','addr','address'])||profileArea||'';
    const meterTail=r.asset?Array.from(r.asset).slice(-5).join(''):'';
    const photos=Array.isArray(raw.photos)?raw.photos:[];
    const inTask=!!raw.inTask;
    const altLocs=Array.isArray(raw.altLocations)?raw.altLocations:[];
    const fmtDist=(a,b)=>{const R=6371000,rd=Math.PI/180,dLat=(b.lat-a.lat)*rd,dLng=(b.lng-a.lng)*rd,h=Math.sin(dLat/2)**2+Math.cos(a.lat*rd)*Math.cos(b.lat*rd)*Math.sin(dLng/2)**2;const m=Math.round(2*R*Math.asin(Math.sqrt(Math.min(1,h))));return m>=1000?((m/1000).toFixed(1)+'公里'):(m+'米');};
    const altLocHtml=altLocs.map((alt,idx)=>'<p class="box-loc-note">备选位置 '+(idx+1)+(boxLoc?'（距主位置 '+fmtDist(boxLoc,alt)+'）':'')+'：'+Number(alt.lat).toFixed(5)+', '+Number(alt.lng).toFixed(5)+(alt.label?' · '+esc(alt.label):'')+(alt.accuracy?'（±'+Math.round(alt.accuracy)+'m）':'')+esc(fmtAttr(alt.author||'',Number(alt.updatedAt||0)))+' <button type="button" class="link-btn" data-alt-nav="'+idx+'">导航</button> <button type="button" class="link-btn secondary" data-alt-promote="'+esc(alt.boxAsset)+'">设为主位置</button> <button type="button" class="link-btn danger" data-alt-del="'+esc(alt.boxAsset)+'">删除</button></p>').join('');
    const boxProfileKey=r.boxAsset||(r.asset?'meter:'+r.asset:'');
    const boxSharedHtml=boxProfileKey?buildBoxSharedCardHtml(boxProfileKey,raw.boxProfile||null,raw.boxPhotoMeta||null,r.boxAsset?'表箱共享档案（同箱互通）':'电表位置档案',raw.streetPhotoMeta||null):'';
    const editBanner=detailEditMode?'<div class="detail-edit-banner">资料修改模式已开启：点击任一项右侧「修改」即可单独修订并同步全班组（以最新修改为准）；改完点右上角「完成」退出。</div>':'';
    const prefs=getUiPrefs();
    const autoTagsArr=Array.isArray(raw.autoTags)?raw.autoTags.filter(k=>k!=='three'):[];
    const manualTagsArr=Array.isArray(raw.manualTags)?raw.manualTags.filter(k=>k!=='three'):[];
    const voltageVal=String(raw.voltage||detailFieldValue(fields,['电压等级','供电电压','计量电压'])||'').trim();
    const catKeys=['pv','ev','irrig','shop','pub'];
    const activeCats=catKeys.filter(k=>autoTagsArr.includes(k)||manualTagsArr.includes(k));
    const catTagsHtml='<div class="ts-cat-row" id="detail-cat-tags" aria-label="电压等级与分类标签">'
      +(voltageVal&&voltageVal!=='#N/A'?'<span class="ts-chip volt">'+esc(voltageVal)+'</span>':'')
      +(inTask?'<button type="button" class="ts-chip task-btn" id="detail-task-pill">今日任务'+(raw.taskTags?' · '+esc(raw.taskTags):'')+'</button>':'')
      +(prefs.detailCompactTags
        ?activeCats.map(k=>{
          const isAuto=autoTagsArr.includes(k),isMan=manualTagsArr.includes(k);
          return '<button type="button" class="ts-cat-btn'+(isAuto?' auto':'')+(isMan?' active':'')+'" data-open-cat-modal="1">'+esc(CAT_META[k].label)+(isAuto&&!isMan?' ·库':'')+'</button>';
        }).join('')
        :catKeys.map(k=>{
          const isAuto=autoTagsArr.includes(k),isMan=manualTagsArr.includes(k);
          return '<button type="button" class="ts-cat-btn'+(isAuto?' auto':'')+(isMan?' active':'')+'" data-set-cat="'+k+'">'+esc(CAT_META[k].label)+(isAuto&&!isMan?' ·库':'')+'</button>';
        }).join(''))
      +'</div>';
    const toolAvailable={
      nav:true,
      ovital:!!boxLoc,
      gps:!!(r.boxAsset||r.asset),
      photo:true,
      sms:true,
      task:true,
      tags:true
    };
    const toolBtnHtml=id=>{
      if(!toolAvailable[id])return '';
      if(id==='nav')return '<button type="button" class="field-tool-btn" data-detail-tool="nav">'+icon('nav')+(boxLoc?'高德导航':'导航')+'</button>';
      if(id==='ovital')return '<button type="button" class="field-tool-btn" data-detail-tool="ovital">'+icon('map')+'奥维查看</button>';
      if(id==='gps')return '<button type="button" class="field-tool-btn" data-detail-tool="gps">'+icon('pin')+(boxLoc?'更新坐标':'记位置')+'</button>';
      if(id==='photo')return '<button type="button" class="field-tool-btn" data-detail-tool="photo">'+icon('camera')+'拍照</button>';
      if(id==='sms')return '<button type="button" class="field-tool-btn" data-detail-tool="sms">'+icon('chat')+'话术</button>';
      if(id==='task')return '<button type="button" class="field-tool-btn'+(inTask?' active':'')+'" data-detail-tool="task">'+icon('task')+(inTask?'已加任务':'+ 任务')+'</button>';
      if(id==='tags')return '<button type="button" class="field-tool-btn" data-detail-tool="tags">'+icon('tag')+'标签</button>';
      return '';
    };
    const menuItemLabel=id=>{
      if(id==='nav')return icon('nav')+'<span>'+(boxLoc?'高德导航':'导航到地址')+'</span>';
      if(id==='ovital')return icon('map')+'<span>奥维查看</span>';
      if(id==='gps')return icon('pin')+'<span>'+(boxLoc?'更新坐标':(r.boxAsset?'记录表箱位置':'记录电表位置'))+'</span>';
      if(id==='photo')return icon('camera')+'<span>拍照留证</span>';
      if(id==='sms')return icon('chat')+'<span>快捷话术</span>';
      if(id==='task')return icon('task')+'<span>'+(inTask?'编辑今日任务标签':'加入今日任务')+'</span>';
      if(id==='tags')return icon('tag')+'<span>管理分类标签</span>';
      return esc(id);
    };
    const outerTools=prefs.detailActionOrder.filter(id=>prefs.detailActionState[id]==='outer'&&toolAvailable[id]);
    const overflowTools=prefs.detailActionOrder.filter(id=>prefs.detailActionState[id]==='menu'&&toolAvailable[id]);
    const moreBtn=$('detail-more-btn'),moreMenu=$('detail-more-menu');
    if(moreBtn&&moreMenu){
      moreMenu.classList.add('hidden');
      moreBtn.setAttribute('aria-expanded','false');
      moreMenu.innerHTML=overflowTools.length
        ?overflowTools.map(id=>'<button type="button" class="detail-more-item" role="menuitem" data-detail-tool="'+id+'">'+menuItemLabel(id)+'</button>').join('')
        :'<div class="detail-more-item empty-item">暂无折叠项</div>';
      moreBtn.onclick=e=>{
        e.stopPropagation();
        if($('detail-copy-menu'))$('detail-copy-menu').classList.add('hidden');
        const hide=moreMenu.classList.toggle('hidden');
        moreBtn.setAttribute('aria-expanded',String(!hide));
      };
    }
    const actionsSlotHtml=outerTools.length
      ?'<div class="'+(outerTools.length===3?'detail-actions-3':'detail-field-tools')+'">'+outerTools.map(toolBtnHtml).join('')+'</div>'
      :'';
    const locBadge=boxLoc
      ?(boxLoc.source==='manual'||(boxLoc.accuracy>0&&boxLoc.accuracy<=1.2)
        ?'<span class="gps-pin-badge manual">人工校准 ±1m</span>'
        :(boxLoc.source==='kml'?'<span class="gps-pin-badge kml">KML导入</span>'
        :(boxLoc.source==='network'
          ?'<span class="gps-pin-badge '+(silentUpgradingKey&&silentUpgradingKey===('detail:'+String(r.account||r.boxAsset||r.asset))?'upgrading':'network')+'">'+(silentUpgradingKey&&silentUpgradingKey===('detail:'+String(r.account||r.boxAsset||r.asset))?'暂定·升精中…':'网络暂定')+'</span>'
          :'<span class="gps-pin-badge gnss">卫星精定</span>')))
      :'';
    const gpsCardHtml=boxLoc
      ?('<div class="detail-gps-card">'
        +'<div class="detail-gps-head"><span>'+(boxLoc.label?esc(boxLoc.label)+' · ':'')+Number(boxLoc.lat).toFixed(6)+', '+Number(boxLoc.lng).toFixed(6)+(boxLoc.accuracy?'（±'+Math.round(boxLoc.accuracy)+'m）':'')+locBadge+'</span>'
        +'<div class="detail-gps-actions"><button type="button" id="detail-gps-tune" class="detail-gps-tune-btn">'+icon('crosshair')+'微调</button><button type="button" id="detail-gps-del" class="link-btn danger">删除</button></div></div>'
        +(nativeSettings.amapKeySet?'<img class="box-static-map" src="https://tongshi.local/amap-static?lat='+encodeURIComponent(boxLoc.lat)+'&lng='+encodeURIComponent(boxLoc.lng)+'" alt="表箱位置小地图" onerror="this.remove()">':'')
        +'</div>'+altLocHtml)
      :'';
    const gpsSectionHtml=gpsCardHtml+footprintHtml
      +(photos.length?'<div class="photo-gallery">'+photos.map((p,idx)=>'<span class="photo-thumb-wrap"><img class="photo-thumb" src="https://tongshi.local/photos/'+esc(p.fileName)+'" data-photo-idx="'+idx+'" alt="现场取证照片">'+(p.caption?'<span class="photo-caption-tag">'+esc(p.caption)+'</span>':'')+'</span>').join('')+'</div>':'');
    const showBoxSection=!!r.boxAsset||detailEditMode;
    const showPhoneSection=!!r.phone||detailEditMode;
    const additionalHtml=additional.map(f=>{
      const hasIdx=f.index!=null&&Number.isFinite(Number(f.index));
      const ck=hasIdx?('raw:'+Number(f.index)):(f.label==='台区'?'area':'');
      const editControl=(detailEditMode&&ck)?edBtn(ck,f.label,f.value):'';
      return '<div class="field-row"><dt>'+esc(f.label)+(ck?edTag(ck):'')+'</dt><dd><span>'+esc(f.value||'—')+'</span>'+editControl+'</dd></div>';
    }).join('');
    const slotMap={
      profile:'<div class="detail-profile"><div class="detail-profile-main"><div class="detail-profile-top"><h2>'+esc(r.name)+edTag('name')+'</h2>'+noteStatusTag+'</div><p>'+esc(profileArea||'暂无台区信息')+edTag('area')+'</p></div>'+(detailEditMode?'<div class="detail-profile-edits">'+edBtn('name','户名',r.name)+edBtn('area','台区',profileArea)+'</div>':'')+'</div>',
      actions:actionsSlotHtml,
      badges:catTagsHtml,
      gpsMap:gpsSectionHtml,
      primaryKeys:'<div class="detail-primary">'
        +'<div class="detail-key single-line-key"><div><label>户号'+edTag('account')+'</label><p>'+esc(r.account||'未填写')+'</p></div><div class="detail-phone-actions">'+edBtn('account','户号',r.account)+'<button class="copy-button" id="copy-account" aria-label="复制户号">'+icon('copy')+'</button></div></div>'
        +'<div class="detail-key single-line-key"><div><label>电表资产号'+edTag('asset')+'</label><p>'+renderAssetSplitHtml(r.asset,false)+'</p></div><div class="detail-phone-actions">'+edBtn('asset','电表资产号',r.asset)+'<button class="copy-button" id="copy-asset" aria-label="复制电表资产号">'+icon('copy')+'</button></div></div>'
        +(showBoxSection
          ?'<div class="detail-key box-position-key'+(positionMissing(r)?' missing':'')+'"><div><label>箱内位置'+edPosTag()+'</label><p>'+esc(boxPosition(r))+'</p></div><div class="detail-phone-actions">'+edBtn('boxPos','箱内位置','')+(r.boxAsset?'<button type="button" class="view-box-button" id="view-box"'+(boxCount?'':' disabled')+'>同箱 '+boxCount+' 块'+icon('chevron')+'</button>':'')+'</div></div>'
          +(r.boxAsset
            ?'<div class="detail-key box-key"><div><label>表箱资产号'+edTag('boxAsset')+'</label><p id="copy-box-sub">'+esc(r.boxAsset)+'</p></div><div class="detail-phone-actions">'+edBtn('boxAsset','表箱资产号',r.boxAsset)+'<button type="button" class="copy-button" id="copy-box-asset" aria-label="复制表箱资产号">'+icon('copy')+'</button></div></div>'
            :'<div class="detail-key box-key"><div><label>表箱资产号'+edTag('boxAsset')+'</label><p>未填写</p></div><div class="detail-phone-actions">'+edBtn('boxAsset','表箱资产号','')+'</div></div>')
          :'')
        +(showPhoneSection?'<div class="detail-key phone-key"><div><label>联系电话'+edTag('phone')+'</label><p>'+esc(r.phone||'未填写')+'</p></div><div class="detail-phone-actions">'+edBtn('phone','联系电话',r.phone)+(r.phone?'<button type="button" class="copy-button" id="copy-phone" aria-label="复制联系电话">'+icon('copy')+'</button><button type="button" class="dial-button solid" id="dial-phone" aria-label="拨号给'+esc(r.name)+'，'+esc(r.phone)+'">'+icon('phone')+'拨号</button>':'')+'</div></div>':'')
        +'</div>'+extraPhonesHtml+(r.phone?'<p class="detail-contact-note">打开系统拨号界面，确认号码后拨出。</p>':''),
      allFields:'<h3 class="detail-section-title">完整用户资料</h3><dl class="detail-fields">'+additionalHtml+'</dl>',
      note:noteHtml,
      boxShared:boxSharedHtml
    };
    const extHtml=Array.isArray(window.TS_DETAIL_EXT_SLOTS)?window.TS_DETAIL_EXT_SLOTS.map(fn=>{try{return fn(raw)||'';}catch(e){return '';}}).join(''):'';
    const orderedBody=prefs.detailSlotOrder.filter(id=>prefs.detailSlotVisible[id]!==false||id==='profile'||id==='primaryKeys').map(id=>slotMap[id]||'').join('');
    $('detail-content').innerHTML=editBanner+orderedBody+extHtml;
    const triggerDetailTool=id=>{
      if(moreMenu)moreMenu.classList.add('hidden');
      if(moreBtn)moreBtn.setAttribute('aria-expanded','false');
      if(id==='nav'){native('navigateTo',[boxLoc?Number(boxLoc.lat):0,boxLoc?Number(boxLoc.lng):0,r.name+(r.boxAsset?'表箱':''),addrText]);return;}
      if(id==='ovital'){
        if(!boxLoc||!window.TSBridge||!window.TSBridge.available())return;
        const mergedTags=Array.isArray(raw.tags)?raw.tags:[];
        const cat=mergedTags.includes('pv')?'pv':mergedTags.includes('ev')?'ev':'normal';
        const useGcj=(($('ov-coord-select')&&$('ov-coord-select').value)==='gcj02');
        window.TSBridge.call('ovital.openPoint',{
          lat:Number(boxLoc.lat),lng:Number(boxLoc.lng),
          label:r.name+(r.boxAsset?'表箱':''),
          category:cat,
          boxKey:r.boxAsset||(r.asset?'meter:'+r.asset:''),
          useGcj02:useGcj,
          description:'户号:'+esc(r.account||'')+' 资产号:'+esc(r.asset||'')+(r.area?' 台区:'+esc(r.area):'')
        }).catch(e=>toast(e.message||'唤起奥维失败',{type:'error'}));
        return;
      }
      if(id==='gps'){triggerFastLocate({targetMode:'detail',boxAsset:r.boxAsset||'',account:r.account||'',asset:r.asset||'',label:r.name||''});return;}
      if(id==='photo'){native('captureEvidencePhoto',[Number(r.id),r.account||'',r.name||'',meterTail,r.boxAsset||'',state.databaseId]);return;}
      if(id==='sms'){openSmsTemplateModal(r);return;}
      if(id==='task'){openTaskAddModal(raw);return;}
      if(id==='tags'){openCatTagsModal(raw);return;}
    };
    if($('detail-task-pill'))$('detail-task-pill').onclick=()=>openTaskAddModal(raw);
    $('detail-content').querySelectorAll('[data-open-cat-modal]').forEach(b=>b.onclick=()=>openCatTagsModal(raw));
    $('detail-content').querySelectorAll('[data-detail-tool]').forEach(btn=>btn.onclick=()=>triggerDetailTool(btn.dataset.detailTool));
    if(moreMenu)moreMenu.querySelectorAll('[data-detail-tool]').forEach(btn=>btn.onclick=()=>triggerDetailTool(btn.dataset.detailTool));
    if($('copy-account'))$('copy-account').onclick=()=>copy(r.account);
    if($('copy-asset'))$('copy-asset').onclick=()=>copy(r.asset);
    if(r.boxAsset){
      if($('copy-box-sub'))$('copy-box-sub').onclick=e=>{if(e.target&&e.target.closest&&e.target.closest('[data-edit-field]'))return;copy(r.boxAsset,'表箱资产号已复制');};
      if($('copy-box-asset'))$('copy-box-asset').onclick=()=>copy(r.boxAsset,'表箱资产号已复制');
      if($('view-box'))$('view-box').onclick=()=>viewBox(r.boxAsset,r.id);
    }
    if(r.phone){if($('copy-phone'))$('copy-phone').onclick=()=>copy(r.phone);if($('dial-phone'))$('dial-phone').onclick=()=>dial(r.phone);}
    const dialTarget=r.phone||validNotePhone||'';
    const bDial=$('detail-bottom-dial'),bNav=$('detail-bottom-nav'),bPhoto=$('detail-bottom-photo'),bCopy=$('detail-copy-toggle'),cMenu=$('detail-copy-menu');
    if(cMenu)cMenu.classList.add('hidden');
    if(bCopy)bCopy.setAttribute('aria-expanded','false');
    if(bDial){bDial.disabled=!dialTarget;bDial.onclick=()=>{if(dialTarget)dial(dialTarget);else toast('此户暂无可拨打电话');};}
    if(bNav)bNav.onclick=()=>triggerDetailTool('nav');
    if(bPhoto)bPhoto.onclick=()=>triggerDetailTool('photo');
    if(bCopy&&cMenu){
      bCopy.onclick=e=>{
        e.stopPropagation();
        if(moreMenu)moreMenu.classList.add('hidden');
        const hide=cMenu.classList.toggle('hidden');
        bCopy.setAttribute('aria-expanded',String(!hide));
      };
    }
    $('detail-content').querySelectorAll('[data-edit-field]').forEach(btn=>btn.onclick=e=>{
      e.stopPropagation();
      openFieldEditModal({colKey:btn.dataset.editField,label:btn.dataset.editLabel||btn.dataset.editField,value:btn.dataset.editVal||''});
    });
    bindBoxSharedCardEvents($('detail-content'),()=>raw.boxProfile||null);
    $('detail-content').querySelectorAll('[data-extra-dial]').forEach(btn=>btn.onclick=()=>dial(btn.dataset.extraDial));
    $('detail-content').querySelectorAll('[data-set-cat]').forEach(btn=>btn.onclick=()=>{
      if(!window.TSBridge||!window.TSBridge.available())return;
      const k=btn.dataset.setCat;
      const cur=Array.isArray(raw.manualTags)?raw.manualTags.slice():[];
      const idx=cur.indexOf(k);
      if(idx>=0)cur.splice(idx,1);else cur.push(k);
      window.TSBridge.call('tags.setManual',{databaseId:state.databaseId,recordId:Number(r.id),tagsCsv:cur.join(',')}).then(res=>{
        raw.manualTags=res.manualTags||cur;
        raw.tags=res.tags||[];
        btn.classList.toggle('active',raw.manualTags.includes(k));
        toast('已更新分类标签',{type:'success'});
        search(false);
      }).catch(e=>toast(e.message||'更新标签失败',{type:'error'}));
    });
    const gpsTune=$('detail-gps-tune');if(gpsTune)gpsTune.onclick=()=>openPinTuner({lat:Number(boxLoc.lat),lng:Number(boxLoc.lng),targetMode:'detail',boxAsset:r.boxAsset||'',account:r.account||'',asset:r.asset||'',label:r.name||''});
    const gpsDel=$('detail-gps-del');if(gpsDel)gpsDel.onclick=()=>openConfirmDialog('删除主位置坐标？','将同步删除全班组的此户/表箱位置坐标（含户号绑定）。','确认删除',()=>send('deleteRecordLocations',[r.boxAsset||'',r.account||'',r.asset||'']));
    $('detail-content').querySelectorAll('[data-alt-nav]').forEach(btn=>btn.onclick=()=>{const a=altLocs[Number(btn.dataset.altNav)];if(a)native('navigateTo',[Number(a.lat),Number(a.lng),r.name+'(备选位置)',a.label||addrText]);});
    $('detail-content').querySelectorAll('[data-alt-promote]').forEach(btn=>btn.onclick=()=>send('promoteAltBoxLocation',[r.boxAsset||('meter:'+r.asset),btn.dataset.altPromote]));
    $('detail-content').querySelectorAll('[data-alt-del]').forEach(btn=>btn.onclick=()=>openConfirmDialog('删除备选位置？','将同步删除全班组的此备选坐标。','确认删除',()=>send('deleteBoxLocation',[btn.dataset.altDel])));
    $('detail-content').querySelectorAll('[data-photo-idx]').forEach(img=>img.onclick=()=>{
      const p=photos[Number(img.dataset.photoIdx)];if(!p)return;
      activePhoto=p;$('photo-large').src='https://tongshi.local/photos/'+p.fileName;document.querySelectorAll('[data-photo-tag]').forEach(b=>b.classList.toggle('active',b.dataset.photoTag===String(p.caption||'')));$('photo-overlay').classList.remove('hidden');
    });
    $('edit-note-btn').onclick=()=>{dialNudgeActive=false;openNoteModal();};
    const dialNoteBtn=$('dial-note-phone');
    if(dialNoteBtn)dialNoteBtn.onclick=()=>dial(validNotePhone);
    $('copy-brief').disabled=false;if($('copy-verify-summary'))$('copy-verify-summary').disabled=false;$('copy-all').disabled=false;$('detail-content').scrollTop=0;
  }
  function copy(value,message){if(!value){toast('这项信息暂未填写');return}if(native('copy',[String(value)]))toast(message||'已复制')}
  function refreshHistory(){if(!ready||busy())return;if(!state.databaseId){historyRows=[];renderHistory();return}latestHistory=send('getHistory',[state.databaseId])}
  function historyDayBucket(value){
    if(!value)return '更早';
    const d=new Date(typeof value==='number'&&value<1e12?value*1000:value);
    if(isNaN(d))return '更早';
    const now=new Date(),yest=new Date(now.getFullYear(),now.getMonth(),now.getDate()-1);
    if(d.toDateString()===now.toDateString())return '今天';
    if(d.toDateString()===yest.toDateString())return '昨天';
    return '更早';
  }
  function renderHistory(){if(!historyRows.length){$('history-list').innerHTML='<div class="empty"><div class="empty-icon">'+icon('clock')+'</div><h3>最近查询会留在这里</h3><p>扫码、提交搜索或打开用户资料后，<br>下次就能快速找回。</p></div>';$('clear-history').disabled=true;return}$('clear-history').disabled=false;let prevGroup='';$('history-list').innerHTML=historyRows.map((h,i)=>{const ts=h.time||h.timestamp||h.createdAt||h.updatedAt;const grp=historyDayBucket(ts);const header=grp!==prevGroup?'<div class="history-day">'+grp+'</div>':'';prevGroup=grp;const q=field(h,['query','q','keyword']);const m=field(h,['mode','type'],'all');const n=field(h,['name','customerName']);const a=field(h,['account','accountNo']);const desc=[modeLabels[m]||'查询',q,a,field(h,['area','station'])].filter((v,i,all)=>v&&all.indexOf(v)===i).join(' · ');return header+'<button class="history-card" data-history="'+i+'"><span class="history-icon">'+icon(m==='scan'||m==='asset'?'scan':m==='box'?'box':'clock')+'</span><span class="history-text"><span class="history-query">'+esc(n||'未找到用户')+'</span><span class="history-desc">'+esc(desc)+'</span></span><span class="history-date">'+esc(date(ts,true))+'</span>'+icon('chevron')+'</button>'}).join('')+'<div class="history-help">本数据库自动保留最近 50 条查询<br>切换数据库后，最近记录也会随之切换</div>';document.querySelectorAll('[data-history]').forEach(el=>el.onclick=()=>{const h=historyRows[Number(el.dataset.history)];state.query=field(h,['query','q','keyword']);state.mode=modeLabels[h.mode]?h.mode:'all';$('search-input').value=state.query;updateFilters();restoreScroll=null;switchTab('query');search(false);const id=h.recordId||h.record_id||h.customerId;if(id)openDetail({id},true);else remember(state.query,state.mode,0)})}
  function updateStats(data){stats=data||{};state.fields=(Array.isArray(stats.fields)?stats.fields:[]).filter(f=>f&&typeof f.label==='string'&&Number.isFinite(Number(f.index))).map(f=>({index:Number(f.index),label:f.label}));const count=Number(stats.count||0);$('header-count').textContent=count.toLocaleString('zh-CN');$('data-count').textContent=count.toLocaleString('zh-CN');const name=stats.databaseId?String(stats.databaseName||stats.source||'未命名数据库'):'尚未添加数据库';$('active-database-name').textContent=name;$('active-database').title='当前数据库：'+name;$('data-name').textContent=name;$('history-database').textContent=stats.databaseId?'当前数据库：'+name:'导入数据库后开始记录最近查询';$('data-source').textContent=stats.source||stats.sourceName||'尚未导入文件';$('data-updated').textContent=date(stats.updatedAt||stats.importedAt);$('data-status').textContent=stats.databaseId?'已就绪 · 离线查询':'导入 CSV，即可开始查询';$('demo-note').classList.toggle('hidden',!(stats.isDemo||name==='数据导入模板（示例）'||String(stats.source||'')==='数据导入模板（示例）'));updateAdvancedUI()}
  function selectProvider(value){provider=value==='alipay'?'alipay':'wechat';const name=provider==='alipay'?'支付宝':'微信';document.querySelectorAll('[data-provider]').forEach(el=>{const active=el.dataset.provider===provider;el.classList.toggle('active',active);el.setAttribute('aria-pressed',String(active))});$('sponsor-provider-title').textContent=name+'收款码';$('sponsor-qr').src='https://tongshi.local/sponsor-'+provider+'.jpg';$('sponsor-qr').alt='开发者'+name+'收款码，长按保存图片';$('sponsor-qr').setAttribute('aria-label','查看'+name+'收款码大图，长按可保存到相册');$('qr-large').src=$('sponsor-qr').src}
  function saveSponsor(){native('saveSponsorImage',[provider])}
  function bindQrLongPress(element,openOnClick){let pressTimer=null,pressPoint=null,suppressClick=false;const cancel=()=>{clearTimeout(pressTimer);pressTimer=null};element.addEventListener('pointerdown',e=>{if(e.pointerType==='mouse'&&e.button!==0)return;cancel();pressPoint={x:e.clientX,y:e.clientY};suppressClick=false;pressTimer=setTimeout(()=>{suppressClick=true;saveSponsor()},550)});element.addEventListener('pointermove',e=>{if(pressPoint&&(Math.abs(e.clientX-pressPoint.x)>10||Math.abs(e.clientY-pressPoint.y)>10))cancel()});element.addEventListener('pointerup',cancel);element.addEventListener('pointercancel',cancel);element.addEventListener('pointerleave',cancel);element.addEventListener('contextmenu',e=>{e.preventDefault();cancel();if(!suppressClick){suppressClick=true;saveSponsor()}});element.addEventListener('click',e=>{if(suppressClick){e.preventDefault();suppressClick=false;return}if(openOnClick){$('qr-large').src=element.src;$('qr-overlay').classList.remove('hidden');$('qr-close').focus()}});element.addEventListener('keydown',e=>{if(openOnClick&&(e.key==='Enter'||e.key===' ')){e.preventDefault();element.click()}})}
  function handleNativeResult(response){let event=response;try{if(typeof event==='string')event=JSON.parse(event)}catch(e){return}if(!event)return;const id=String(event.id==null?'':event.id),meta=requests[id],data=event.data;if(id)delete requests[id];
    if(event.type==='export'){if(event.error)toast(String(event.error));else if(data&&data.cancelled)toast('已取消导出');else toast(data&&data.name?'已导出 '+data.name:'CSV 已导出到选定位置');return}
    if(event.type==='saveImage'){if(event.error)toast(String(event.error));else toast(data&&data.message||'收款码已保存到相册');return}
    if(event.type==='importStart'){if(switching)return;importing=true;pendingImport=false;invalidate();$('search-input').blur();$('confirm-modal').classList.add('hidden');$('import-modal').classList.remove('hidden');$('import-feedback').classList.add('hidden');$('import-message').textContent='正在读取和整理用户数据…';return}
    if(event.type==='importProgress'){if(data&&data.message)$('import-message').textContent=data.message;return}
    if(event.type==='import'){if(event.error){importing=false;pendingImport=false;$('import-modal').classList.add('hidden');$('import-feedback').textContent='导入失败：'+String(event.error)+'。已有数据库仍可使用。';$('import-feedback').classList.remove('hidden');switchTab('data');search(false);toast('导入未完成，详情见下方说明');return}if(data&&data.cancelled){importing=false;$('import-modal').classList.add('hidden');return}importing=true;pendingImport=true;invalidate();$('import-modal').classList.remove('hidden');$('import-message').textContent='正在打开新导入的数据库…';refreshStats({afterImport:true});return}
    if(event.type==='scan'){if(event.error){toast(String(event.error));return}const barcode=typeof data==='string'?data:data&&(data.barcode||data.value);if(barcode){lastScanFromPhoto=!!(data&&typeof data==='object'&&data.fromPhoto);pendingBarcode=String(barcode).trim();}return}
    if(event.type==='scanBatch'){if(event.error){toast(String(event.error));return}const codes=data&&Array.isArray(data.barcodes)?data.barcodes:[];if(codes.length){lastBatchFromPhoto=!!(data&&data.fromPhoto);pendingBatch=codes.map(x=>String(x||'').trim()).filter(Boolean);}return}
    if(event.type==='nativeSettings'){if(!event.error&&data&&typeof data==='object'){Object.assign(nativeSettings,data);if(!state.fontScaleUserSet&&data.recommendedFontScale){const rec=normalizeFontScale(data.recommendedFontScale);if(rec!==state.fontScale){state.fontScale=rec;applyAppearance(false);save();}}syncSettingsUI();}return}
    if(event.type==='soundTested'){if(data){nativeSettings.alarmStream=!!data.alarmStream;nativeSettings.streamMuted=!!data.muted;nativeSettings.mediaMuted=!!data.mediaMuted;if(data.volumePercent!=null)nativeSettings.streamPercent=Number(data.volumePercent);syncSettingsUI();const ch=data.alarmStream?'闹钟强提醒':'媒体音量';const pct=data.volumePercent!=null?data.volumePercent+'%':'';const eng=data.engine?(' · '+String(data.engine)):'';const box=$('sound-test-status');if(box){box.classList.remove('hidden');box.textContent=data.muted?'提示：'+ch+'音量为 0%，虽已发起发声'+eng+'但手机当前静音，请按音量+调大'+(data.alarmStream?'':'或改用闹钟强提醒'):(data.played?'已触发发声（'+ch+' '+pct+eng+'）':'音频输出受限：'+(data.error||'请检查系统音量'));}if(data.muted)toast(data.alarmStream?'闹钟通道音量为 0%，请按音量+调大':'手机媒体音量为 0%，请按音量+或切换闹钟强提醒');}return}
    if(event.type==='cacheCleared'){if(event.error)toast(String(event.error));else{const c=Number(data&&data.clearedFiles||0);toast(c>0?'已清理 '+c+' 个临时缓存文件':'当前无残留临时缓存文件');}return}
    if(event.type==='updateChecked'){const box=$('update-check-status');if(box)box.classList.remove('hidden');if(event.error){if(box)box.textContent='检查更新失败：'+String(event.error);toast('检查更新失败，可点右侧打开蒲公英下载页');return}const st=data&&data.status||'';if(st==='available'){if(box)box.textContent='发现新版本 v'+String(data.versionName||'')+'，已弹出更新提示（可在蒲公英下载）。';}else if(st==='latest'){if(box)box.textContent='当前已是最新版本 v'+String(data.currentVersionName||data.versionName||'3.0.0');toast('当前已是最新版本');}else{const msg=String(data&&data.message||'请检查网络连接后重试');if(box)box.textContent='暂未获取到版本信息：'+msg;toast('暂未获取到更新信息，可点右侧打开蒲公英');}return}
    if(event.type==='notesBackupImported'){if(event.error)toast(String(event.error));else if(data&&data.cancelled)toast('已取消导入备注包');else{const m=Number(data&&data.imported||0)+Number(data&&data.updated||0),s=Number(data&&data.skipped||0),u=Number(data&&data.unmatched||0),loc=Number(data&&data.locationsImported||0);toast('已恢复 '+m+' 条备注'+(loc?'、'+loc+' 个表箱坐标':'')+(s?'，跳过 '+s+' 条':'')+(u?'，未匹配 '+u+' 条':''));refreshStats();refreshDiagnostics();refreshDatabases();search(false);}return}
    if(event.type==='remoteNotice'){if(data&&data.id&&(data.title||data.content)){activeNotice=data;const b=$('remote-notice-banner');if(b){$('remote-notice-title').textContent=data.title||'通知';$('remote-notice-content').textContent=data.content||'';const lk=$('remote-notice-link');if(lk)lk.classList.toggle('hidden',!data.url);b.classList.remove('hidden');}}return}
    if(event.type==='crashStatus'){const el=$('crash-status-note');if(el&&data){const cnt=Number(data.count||0),rt=Number(data.runtimeCount||0);const kb=Math.max(0,Math.round(Number(data.runtimeBytes||0)/1024));el.textContent='运行日志 '+rt+' 条（'+kb+' KB） · 崩溃记录 '+cnt+' 条（源头脱敏，不含台账隐私）';}return}
    if(event.type==='runtimeLogs'){if(event.error){toast('读取运行日志失败：'+String(event.error));return}renderRuntimeLogsModal(data||{});return}
    if(event.type==='diagnosticSummary'){if(event.error){toast('生成诊断摘要失败：'+String(event.error));return}if(data&&data.text)copy(String(data.text),'诊断报告摘要已复制，可直接粘贴发微信');return}
    if(event.type==='crashCleared'){toast('已清空全部崩溃与运行诊断日志');send('getCrashStatus',[]);if($('runtime-logs-modal')&&!$('runtime-logs-modal').classList.contains('hidden'))loadRuntimeLogs();return}
    if(event.type==='appLockStatus'){if(event.error){toast(String(event.error));return}if(data){appLockState=data;setPill('setting-app-lock',!!data.enabled,'已开启','未开启');const bioRow=$('row-lock-bio');if(bioRow)bioRow.classList.toggle('hidden',!(data.enabled&&data.biometricSupported));setPill('setting-lock-bio',!!data.biometric,'已开启','已关闭');}return}
    if(event.type==='boxLocationSaved'){if($('gnss-modal'))$('gnss-modal').classList.add('hidden');if(event.error){toast(String(event.error),{type:'error'});return}if(data&&currentDetail){currentDetail.boxLocation=data;renderDetail(currentDetail);toast('高精度 GPS 坐标已保存（已绑定户号，换表不丢）',{type:'success'});scheduleAutoWebDavSync();}return}
    if(event.type==='gnssProgress'){handleGnssProgressEvent(event.error,data);return}
    if(event.type==='gnssConverged'){handleGnssConvergedEvent(data);return}
    if(event.type==='fastLocSaved'){handleFastLocSavedEvent(event.error,data);return}
    if(event.type==='silentGpsUpgraded'){handleSilentGpsUpgradedEvent(data);return}
    if(event.type==='silentGpsEnded'){handleSilentGpsEndedEvent(data);return}
    if(event.type==='kmlFileStaged'){if(event.error){toast(String(event.error),{type:'error'});return}if(data&&data.fileName){openOvitalModal('import');if($('ov-imp-file-pill')){$('ov-imp-file-pill').textContent='已选文件：'+data.fileName;$('ov-imp-file-pill').classList.remove('hidden');}runKmlImportPreview();}return}
    if(event.type==='surveyScanResult'){handleSurveyScanResult(data);return}
    if(event.type==='surveyBundleMerged'){
      if(event.error){toast(String(event.error),{type:'error'});return}
      const d=data||{};
      toast('协作包合并完成：新增 '+Number(d.boxesAdded||0)+' 箱、融合 '+Number(d.boxesMerged||0)+' 箱、新增 '+Number(d.metersAdded||0)+' 块表'+(Number(d.photosMerged||0)?'、补图 '+d.photosMerged+' 张':''),{type:'success'});
      if(d.projectId)loadSurveyProject(d.projectId);
      else loadSurveyProjects();
      return;
    }
    if(event.type==='autoGpsRecorded'){
      if(data&&data.skipped){
        const rc=String(data.reasonCode||'');
        if(!autoGpsPermWarned&&(rc==='gps_disabled'||rc==='coarse_only'||rc==='no_permission')){
          autoGpsPermWarned=true;
          if(rc==='gps_disabled')toast('手机未开定位开关，本次扫码未自动记录 GPS（开启系统定位即可）');
          else if(rc==='coarse_only')toast('当前仅授予模糊位置，扫码无法自动定位（请去设置→权限开启确切位置）');
          else toast('尚未授予定位权限，本次扫码未自动记录 GPS（可去设置→权限体检开启）');
        }
        return;
      }
      const patchRowsGps=(locKeyCandidate)=>{
        const lk=String(locKeyCandidate||'').trim().toLowerCase();
        if(!lk||!Array.isArray(currentRows)||!currentRows.length)return;
        let touched=false;
        currentRows.forEach(raw=>{
          const n=normalize(raw);
          const rk=(n.boxAsset||(n.asset?('meter:'+n.asset):'')).toLowerCase();
          const mk=n.asset?('meter:'+n.asset).toLowerCase():'';
          if(rk===lk||mk===lk||(n.boxAsset&&n.boxAsset.toLowerCase()===lk)){
            if(!raw.hasGps){raw.hasGps=true;touched=true;}
          }
        });
        if(touched)renderRows();
      };
      if(data&&data.saved&&data.addedAlt){
        const d=Number(data.distanceMeters||0);
        const distTxt=d>=1000?((d/1000).toFixed(1)+' 公里'):(d+' 米');
        const lbl=data.location&&data.location.label?(' · '+data.location.label):'';
        toast('检测到位置偏差约 '+distTxt+'，已保留原位置并新增备选位置'+lbl);
        if(currentDetail&&Array.isArray(data.allLocations)&&data.allLocations.length){
          const base=data.allLocations[0].boxAsset;
          if(currentDetail.boxAsset===base||('meter:'+currentDetail.asset)===base){
            currentDetail.boxLocation=data.allLocations[0];
            currentDetail.altLocations=data.allLocations.slice(1);
            renderDetail(currentDetail);
          }
        }
        patchRowsGps(data.locKey||(data.location&&data.location.boxAsset));
        scheduleAutoWebDavSync();
        return;
      }
      if(data&&data.saved&&data.location){
        const acc=Math.round(Number(data.location.accuracy||0));
        const lbl=data.location.label?(' · '+data.location.label):'';
        const srcTxt=data.source==='network'?'网络兜底':'卫星';
        if(!data.isUpgrade){
          toast('已自动记录 GPS（'+srcTxt+(acc>0?' ±'+acc+'m':'')+'）'+lbl);
        }
        if(currentDetail&&(currentDetail.boxAsset===data.location.boxAsset||('meter:'+currentDetail.asset)===data.location.boxAsset)){
          currentDetail.boxLocation=data.location;
          renderDetail(currentDetail);
        }
        patchRowsGps(data.locKey||data.location.boxAsset);
        scheduleAutoWebDavSync();
      }
      return;
    }
    if(event.type==='webDavSaved'){if(event.error){toast('配置保存或测试失败：'+String(event.error));if($('webdav-status'))$('webdav-status').textContent='连接失败：'+String(event.error);return}if(data&&data.settings){nativeSettings=Object.assign({},nativeSettings,data.settings);syncSettingsUI();}if($('webdav-pass'))$('webdav-pass').value='';toast('坚果云 / WebDAV 配置已保存并连接成功');return}
    if(event.type==='webDavConfigImported'){if(event.error){toast('二维码导入失败：'+String(event.error));return}if(data&&data.settings){nativeSettings=Object.assign({},nativeSettings,data.settings);syncSettingsUI();}toast('已通过二维码导入坚果云同步配置并验证连通');if(state.tab==='query')send('syncWebDavNow',[state.databaseId]);return}
    if(event.type==='webDavTested'){if(event.error){toast('连接失败：'+String(event.error));return}toast('WebDAV 连通正常（目录内 '+Number(data&&data.fileCount||0)+' 个同步包）');return}
    if(event.type==='permissionsStatus'){if(!event.error&&data&&typeof data==='object'){permStatus=data;renderPermissionsCard();}return}
    if(event.type==='customTagsLoaded'){if(!event.error&&data&&typeof data==='object'){state.customFieldTags=normalizeCustomTags(data);renderCustomTagsSettings();save();}return}
    if(event.type==='customTagsSaved'){if(event.error)toast('保存标签失败：'+String(event.error));return}
    if(event.type==='fieldEditScanned'){if(data&&data.value&&$('field-edit-input')){$('field-edit-input').value=String(data.value).trim();toast('已扫码填入：'+String(data.value).trim());}return}
    if(event.type==='recordFieldUpdated'){if(event.error||!data){toast(String(event.error||'修改保存失败'));return}if($('field-edit-modal'))$('field-edit-modal').classList.add('hidden');activeFieldEdit=null;if(state.detailId&&String(state.detailId)===String(data.id))renderDetail(data);const hitIdx=currentRows.findIndex(x=>String(x.id)===String(data.id));if(hitIdx>=0){currentRows[hitIdx]=Object.assign({},currentRows[hitIdx],{name:data.name,account:data.account,area:data.area,asset:data.asset,boxAsset:data.boxAsset,boxRow:data.boxRow,boxColumn:data.boxColumn,phone:data.phone});renderRows();}toast('资料已修改并同步');scheduleAutoWebDavSync();return}
    if(event.type==='boxProfileSaved'){if(event.error){toast('保存表箱档案失败：'+String(event.error));return}if($('box-profile-modal'))$('box-profile-modal').classList.add('hidden');const savedKey=String(data&&data.boxAsset||activeBoxProfileKey||'');const hasContent=!!(data&&((Array.isArray(data.tags)&&data.tags.length)||String(data.note||'').trim()));const cleanBp=hasContent?data:null;if(currentDetail){const dk=currentDetail.boxAsset||(currentDetail.asset?'meter:'+currentDetail.asset:'');if(dk&&dk.toLowerCase()===savedKey.toLowerCase()){if(cleanBp)currentDetail.boxProfile=cleanBp;else delete currentDetail.boxProfile;renderDetail(currentDetail);}}if(resultContext.matchType==='box'&&resultContext.boxAsset&&resultContext.boxAsset.toLowerCase()===savedKey.toLowerCase()){activeBoxSummary=Object.assign({},activeBoxSummary||{boxAsset:resultContext.boxAsset},{boxProfile:cleanBp});renderBoxSharedBanner();}toast(cleanBp?'表箱共享档案已保存并同步全班组':'已清空表箱共享档案');scheduleAutoWebDavSync();return}
    if(event.type==='boxPhotoSaved'){
      if(event.error){toast(String(event.error));return}
      const savedKey=String(data&&data.boxAsset||'');
      if(svBox&&savedKey===('survey:'+svBox.id)){svBox.hasPhoto=true;svBox.photoSha1=String(data.sha1||'');if(!svBox.hasStreetPhoto)svShowStreetChain=true;renderSurveyBox();if(!svBox.hasGps)triggerSurveyAutoLocate(svBox.id);if($('box-photo-overlay')&&!$('box-photo-overlay').classList.contains('hidden')&&activeBoxPhotoKey===savedKey)$('box-photo-large').src='https://tongshi.local/box-photo?box='+encodeURIComponent(savedKey)+'&v='+encodeURIComponent(data.sha1||Date.now());toast('表箱近景照已保存',{type:'success'});return}
      if(svBox&&savedKey===('survey:'+svBox.id+':street')){svBox.hasStreetPhoto=true;svBox.streetPhotoSha1=String(data.sha1||'');svShowStreetChain=false;renderSurveyBox();if(!svBox.hasGps)triggerSurveyAutoLocate(svBox.id);if($('box-photo-overlay')&&!$('box-photo-overlay').classList.contains('hidden')&&activeBoxPhotoKey===savedKey)$('box-photo-large').src='https://tongshi.local/box-photo?box='+encodeURIComponent(savedKey)+'&v='+encodeURIComponent(data.sha1||Date.now());toast('街道远景照已保存',{type:'success'});return}
      const isStreet=savedKey.toLowerCase().endsWith(':street');
      const baseKey=isStreet?savedKey.slice(0,-7):savedKey;
      if(currentDetail){
        const dk=currentDetail.boxAsset||(currentDetail.asset?'meter:'+currentDetail.asset:'');
        if(dk&&dk.toLowerCase()===baseKey.toLowerCase()){
          if(isStreet)currentDetail.streetPhotoMeta=data;else currentDetail.boxPhotoMeta=data;
          renderDetail(currentDetail);
        }
      }
      if(resultContext.matchType==='box'&&resultContext.boxAsset&&resultContext.boxAsset.toLowerCase()===baseKey.toLowerCase()){
        activeBoxSummary=Object.assign({},activeBoxSummary||{boxAsset:resultContext.boxAsset},isStreet?{streetPhotoMeta:data}:{boxPhotoMeta:data});
        renderBoxSharedBanner();
      }
      if($('box-photo-overlay')&&!$('box-photo-overlay').classList.contains('hidden')&&activeBoxPhotoKey.toLowerCase()===savedKey.toLowerCase()){
        $('box-photo-large').src='https://tongshi.local/box-photo?box='+encodeURIComponent(savedKey)+'&v='+encodeURIComponent(data.sha1||Date.now());
      }
      toast((isStreet?'街道远景照':'表箱近景照')+'已压缩保存并同步全班组',{type:'success'});
      scheduleAutoWebDavSync();
      return
    }
    if(event.type==='boxPhotoDeleted'){
      if(event.error){toast(String(event.error));return}
      const delKey=String(data&&data.boxAsset||'');
      if(svBox&&delKey===('survey:'+svBox.id)){svBox.hasPhoto=false;svBox.photoSha1='';if($('box-photo-overlay'))$('box-photo-overlay').classList.add('hidden');renderSurveyBox();toast('已删除表箱近景照');return}
      if(svBox&&delKey===('survey:'+svBox.id+':street')){svBox.hasStreetPhoto=false;svBox.streetPhotoSha1='';if($('box-photo-overlay'))$('box-photo-overlay').classList.add('hidden');renderSurveyBox();toast('已删除街道远景照');return}
      const isStreet=delKey.toLowerCase().endsWith(':street');
      const baseKey=isStreet?delKey.slice(0,-7):delKey;
      if(currentDetail){
        const dk=currentDetail.boxAsset||(currentDetail.asset?'meter:'+currentDetail.asset:'');
        if(dk&&dk.toLowerCase()===baseKey.toLowerCase()){
          if(isStreet)delete currentDetail.streetPhotoMeta;else delete currentDetail.boxPhotoMeta;
          renderDetail(currentDetail);
        }
      }
      if(resultContext.matchType==='box'&&resultContext.boxAsset&&resultContext.boxAsset.toLowerCase()===baseKey.toLowerCase()){
        activeBoxSummary=Object.assign({},activeBoxSummary||{boxAsset:resultContext.boxAsset},isStreet?{streetPhotoMeta:null}:{boxPhotoMeta:null});
        renderBoxSharedBanner();
      }
      if($('box-photo-overlay'))$('box-photo-overlay').classList.add('hidden');
      toast('已删除'+(isStreet?'街道远景照':'表箱近景照')+'并同步');
      scheduleAutoWebDavSync();
      return
    }
    if(event.type==='boxSharedSummary'){if(!event.error&&data&&resultContext.matchType==='box'&&resultContext.boxAsset&&String(data.boxAsset||'').toLowerCase()===resultContext.boxAsset.toLowerCase()){activeBoxSummary=data;renderBoxSharedBanner();}return}
    if(event.type==='scanFootprintRecorded'){return}
    if(event.type==='webDavSynced'){if(event.error){toast('同步失败：'+String(event.error));return}if(data&&data.settings){nativeSettings=Object.assign({},nativeSettings,data.settings);syncSettingsUI();}const lm=Number(data&&data.locationsMerged||0),nm=Number(data&&data.notesMerged||0),ld=Number(data&&data.locationsDeleted||0),pm=Number(data&&data.profilesMerged||0),om=Number(data&&data.overridesMerged||0),phm=Number(data&&data.photosMerged||0),pf=Number(data&&data.peerFiles||0);const extras=[pm?'档案+'+pm:'',om?'修订+'+om:'',phm?'环境照+'+phm:'',data&&data.customTagsMerged?'标签已同步':''].filter(Boolean);if(data&&data.customTagsMerged)send('loadCustomTagsSync',[]);if(om>0)search(false);if(state.detailId&&(lm+nm+ld+pm+om+phm>0||Number(data&&data.footprintsMerged||0)>0))latestDetail=send('getDetail',[Number(state.detailId),state.databaseId]);toast('同步完成：已上传本机，拉取 '+pf+' 个同事包（定位+'+lm+(ld?'，删除'+ld:'')+'，备注+'+nm+(extras.length?'，'+extras.join('，'):'')+'）');return}
    if(event.type==='webDavAutoSynced'){if(data&&data.settings){nativeSettings=Object.assign({},nativeSettings,data.settings);syncSettingsUI();}const lm=Number(data&&data.locationsMerged||0),nm=Number(data&&data.notesMerged||0),ld=Number(data&&data.locationsDeleted||0),pm=Number(data&&data.profilesMerged||0),fm=Number(data&&data.footprintsMerged||0),om=Number(data&&data.overridesMerged||0),phm=Number(data&&data.photosMerged||0),phd=Number(data&&data.photosDeleted||0);if(data&&data.customTagsMerged)send('loadCustomTagsSync',[]);const totalDelta=lm+nm+ld+pm+fm+om+phm+phd;if(totalDelta>0){const extras=[pm?'档案 '+pm:'',om?'修订 '+om:'',phm?'环境照 '+phm:'',data&&data.customTagsMerged?'标签已更新':''].filter(Boolean);if(lm+nm+ld+pm+om+phm+phd>0)toast('已自动同步同事更新（定位 '+lm+(ld?'，清理 '+ld:'')+'，备注 '+nm+(extras.length?'，'+extras.join('，'):'')+'）');if(om>0)search(false);if(state.detailId)latestDetail=send('getDetail',[Number(state.detailId),state.databaseId]);if(resultContext.matchType==='box'&&resultContext.boxAsset)send('getBoxSharedSummary',[resultContext.boxAsset]);}return}
    if(event.type==='boxLocationPromoted'){if(event.error){toast(String(event.error));return}if(data&&currentDetail&&Array.isArray(data.allLocations)&&data.allLocations.length){currentDetail.boxLocation=data.allLocations[0];currentDetail.altLocations=data.allLocations.slice(1);renderDetail(currentDetail);toast('已将该备选位置设为主位置并同步');}return}
    if(event.type==='landmarksBackfilled'){if(event.error){toast(String(event.error));return}const u=Number(data&&data.updated||0),chk=Number(data&&data.checked||0);toast(u>0?('已补全 '+u+'/'+chk+' 个表箱村名地标并同步'):(chk===0?'所有坐标均已有地标，无需补全':'暂未获取到新地标，请检查网络或高德 Key'));if(u>0)send('listNearbyBoxes',[state.databaseId]);return}
    if(event.type==='databaseTrashed'||event.type==='databaseRestored'){switching=false;$('switch-modal').classList.add('hidden');if(event.error){toast(String(event.error));return}if(data&&data.stats)resetForDatabase(data.stats);if(data&&Array.isArray(data.databases))renderDatabases(data.databases);if(data&&Array.isArray(data.trashed))renderTrashedDatabases(data.trashed);search(false);refreshHistory();toast(event.type==='databaseTrashed'?'已移入回收站（7天内可还原）':'已从回收站还原并切换');return}
    if(event.type==='trashedDatabases'){if(!event.error)renderTrashedDatabases(Array.isArray(data)?data:[]);return}
    if(event.type==='teamBundlePacked'){if(event.error){toast('打包上传失败：'+String(event.error));return}toast('加密班组分享包已上传坚果云（'+String(data&&data.datasetName||'')+(data&&data.hasAmapKey?' + 高德Key':'')+(data&&data.hasSettings?' + 全部设置':'')+(data&&data.hasMeterCheck?' + 小工具配置':'')+(data&&data.hasCloudOcrKeys?'(含云OCR密钥)':'')+'），请展示下方二维码并当面告知密码');const ts=Date.now();[['bundle-qr-panel','bundle-qr-img'],['set-bundle-qr-panel','set-bundle-qr-img']].forEach(([pid,iid])=>{const p=$(pid),img=$(iid);if(p&&img){p.classList.remove('hidden');img.src='https://tongshi.local/bundle-qr.png?t='+ts;}});return}
    if(event.type==='teamBundleImported'){if(event.error){toast('班组包导入失败：'+String(event.error));return}if(data&&data.settings){nativeSettings=Object.assign({},nativeSettings,data.settings);}if(data&&data.forceCloudSettings){state.theme='light';state.skin='cobalt';state.highContrast=false;state.fontScale='normal';state.autoCollapse=true;state.defaultAllFields=false;state.dialNudge=true;}if(data&&data.uiSettings&&typeof data.uiSettings==='object'){const ui=data.uiSettings;if(ui.theme==='dark'||ui.theme==='light')state.theme=ui.theme;if(ui.skin)state.skin=normalizeSkin(ui.skin);if(typeof ui.highContrast==='boolean')state.highContrast=ui.highContrast;if(ui.fontScale)state.fontScale=normalizeFontScale(ui.fontScale);if(typeof ui.autoCollapse==='boolean')state.autoCollapse=ui.autoCollapse;if(typeof ui.defaultAllFields==='boolean')state.defaultAllFields=ui.defaultAllFields;if(typeof ui.dialNudge==='boolean')state.dialNudge=ui.dialNudge;if(ui.customFieldTags&&typeof ui.customFieldTags==='object'){state.customFieldTags=normalizeCustomTags(ui.customFieldTags);renderCustomTagsSettings();send('saveCustomTagsSync',[JSON.stringify(state.customFieldTags)]);}if(Array.isArray(ui.customTaskTags)&&ui.customTaskTags.length){state.customTaskTags=normalizeTagArray(ui.customTaskTags,DEFAULT_TASK_TAGS);renderDetailAndTaskPrefs();}if(Array.isArray(ui.surveySpecs)&&ui.surveySpecs.length)state.surveySpecs=ui.surveySpecs;if(Array.isArray(ui.surveyBoxTags)&&ui.surveyBoxTags.length)state.surveyBoxTags=ui.surveyBoxTags;if(Array.isArray(ui.surveySlotTags)&&ui.surveySlotTags.length)state.surveySlotTags=ui.surveySlotTags;if(typeof ui.surveyStrictPrefix==='boolean')state.surveyStrictPrefix=ui.surveyStrictPrefix;}applyAppearance(true);updateAdvancedUI();syncSettingsUI();if(data&&data.databaseId){state.databaseId=data.databaseId;state.detailId=null;state.query='';resetAdvancedState();save();switchTab('query');}refreshDatabases();refreshStats();const mig=Number(data&&data.migratedNotes||0);toast('已全面切换云端数据库与设置：'+String(data&&data.datasetName||'')+'（'+Number(data&&data.importedRows||0)+' 条'+(mig>0?'，自动迁移 '+mig+' 条旧备注':'')+(data&&data.amapKeyImported?'，含高德Key':'')+(data&&data.meterCheckImported?'，含小工具配置':'')+(data&&data.cloudOcrKeysImported?'及云OCR密钥':'')+'）');return}
    if(event.type==='boxLocationDeleted'){const delKey=data&&data.boxAsset?String(data.boxAsset):'';if(currentDetail){if(Array.isArray(currentDetail.altLocations)&&currentDetail.altLocations.some(a=>a.boxAsset===delKey)){currentDetail.altLocations=currentDetail.altLocations.filter(a=>a.boxAsset!==delKey);toast('已删除备选位置');}else{delete currentDetail.boxLocation;toast('已删除表箱坐标');}renderDetail(currentDetail);}return}
    if(event.type==='photoAdded'){if(event.error){toast(String(event.error));return}if(data&&data.photo&&currentDetail&&String(currentDetail.id)===String(data.recordId)){currentDetail.photos=[data.photo].concat(Array.isArray(currentDetail.photos)?currentDetail.photos:[]);renderDetail(currentDetail);toast('带水印现场照片已保存');}return}
    if(event.type==='photoDeleted'){if(event.error){toast(String(event.error));return}if(currentDetail&&Array.isArray(currentDetail.photos)){currentDetail.photos=currentDetail.photos.filter(p=>String(p.id)!==String(data&&data.id));renderDetail(currentDetail);}toast('照片已删除');return}
    if(event.type==='photoCaptionUpdated'){if(event.error){toast(String(event.error));return}if(currentDetail&&Array.isArray(currentDetail.photos)&&data){currentDetail.photos.forEach(p=>{if(String(p.id)===String(data.id))p.caption=data.caption;});if(activePhoto&&String(activePhoto.id)===String(data.id))activePhoto.caption=data.caption;renderDetail(currentDetail);}toast('照片标签已更新');return}
    if(event.type==='favoriteToggled'){if(event.error){toast(String(event.error));return}if(currentDetail&&data&&String(currentDetail.id)===String(data.recordId)){currentDetail.isFavorite=!!data.isFavorite;const fb=$('detail-fav-btn');if(fb){fb.classList.toggle('active',!!data.isFavorite);fb.setAttribute('aria-pressed',String(!!data.isFavorite));}toast(data.isFavorite?'已加入星标收藏':'已取消收藏');if(historySubTab==='favorites'&&state.tab==='history')send('listFavorites',[state.databaseId]);}return}
    if(event.type==='favoritesList'){if(!event.error)renderFavorites(Array.isArray(data)?data:[]);return}
    if(event.type==='areaStats'){if(!event.error)renderAreaStats(data||{});return}
    if(event.type==='openDetailByAsset'){
      if(data&&data.record&&data.record.id){switchTab('query');openDetail({id:data.record.id},false);}
      else{
        const q=String((data&&(data.assetNo||data.accountNo))||'').trim();
        if(q){clearResultContext();boxHighlightId=null;resetAdvancedState();state.query=q;state.mode='all';if($('search-input'))$('search-input').value=q;updateFilters();switchTab('query');search(false);toast('已在速查中检索：'+q);}
      }
      return;
    }
    if(event.type==='mergeImported'){importing=false;$('import-modal').classList.add('hidden');if(event.error){toast('增量合并失败：'+String(event.error));return}const d=data||{};toast('增量合并完成：新增 '+Number(d.added||0)+'，更新 '+Number(d.updated||0)+'，换表 '+Number(d.meterReplaced||0)+'（已自动快照）');refreshStats();refreshDiagnostics();refreshDatabases();search(false);return}
    if(event.type==='snapshotsList'){if(!event.error)renderSnapshots(Array.isArray(data)?data:[]);return}
    if(event.type==='snapshotCreated'){if(event.error){toast(String(event.error));return}if(data&&Array.isArray(data.snapshots))renderSnapshots(data.snapshots);toast('已创建本地安全快照');return}
    if(event.type==='snapshotRestored'){if(event.error){toast('回滚失败：'+String(event.error));return}if($('snapshots-modal'))$('snapshots-modal').classList.add('hidden');if(data&&data.stats)resetForDatabase(data.stats);if(data&&Array.isArray(data.databases))renderDatabases(data.databases);search(false);refreshHistory();refreshDiagnostics();toast('已从快照完整回滚');return}
    if(event.type==='taskToggled'){if(event.error){toast(String(event.error));return}if(currentDetail&&data){currentDetail.inTask=!!data.inTask;renderDetail(currentDetail);updateTaskBadge(Number(data.totalTasks||0));toast(data.inTask?'已加入今日任务清单':'已从今日任务移出');}return}
    if(event.type==='tasksImported'){if(event.error){toast(String(event.error));return}if(data){toast('新增 '+Number(data.added||0)+' 户任务'+(data.alreadyIn?'，已在清单 '+data.alreadyIn+' 户':'')+(data.unmatched?'，未匹配 '+data.unmatched+' 户':''));updateTaskBadge(Number(data.totalTasks||0));if($('tasks-modal')&&!$('tasks-modal').classList.contains('hidden'))latestTasks=send('listTasks',[taskFilter,state.databaseId]);}return}
    if(event.type==='tasksList'||event.type==='tasksCleared'){if(data){tasksData=data;updateTaskBadge(Math.max(0,Number(data.total||0)-Number(data.doneCount||0)));renderTasksModal();}return}
    if(event.type==='amapKeySaved'){if(event.error){toast(String(event.error));return}const isSet=!!(data&&data.set);toast(isSet?'个人高德 Web 服务 Key 已保存在本机':'已清空高德 Key，恢复本地坐标纠偏模式');if(!isSet&&$('amap-key-input'))$('amap-key-input').value='';renderNetStatusPill();return}
    if(event.type==='amapKeyTested'){if(event.error){toast(String(event.error));return}const msg=String(data&&data.message||'测试完成');if($('amap-key-status'))$('amap-key-status').textContent=msg;toast(msg);return}
    if(event.type==='voiceResult'){if(event.error){toast(String(event.error));return}const txt=String(data&&data.text||'').trim();if(!txt)return;if($('tail-keypad-modal'))$('tail-keypad-modal').classList.add('hidden');state.query=txt;state.mode=(data&&data.isDigits&&txt.length>=4&&txt.length<=8)?'tail':'all';$('search-input').value=txt;updateFilters();switchTab('query');search(false);toast((data&&data.isDigits?'语音识别尾号：':'语音搜索：')+txt);return}
    if(event.type==='nearbyBoxes'){if(event.error){toast(String(event.error));return}renderNearbyModal(data||{});return}
    // Request generation prevents a response from a previous database being shown after a switch.
    if(!meta||meta.generation!==generation)return;
    if(event.type==='bootstrapHome'){
      if(event.error||!data||!validStats(data.stats)){
        send('loadState');refreshStats();return;
      }
      initialState=data.state&&typeof data.state==='object'?data.state:{};
      stats=data.stats;
      stateLoaded=true;
      statsLoaded=true;
      applyHydratedInitialState(initialState);
      state.databaseId=String(stats.databaseId||'');
      ready=true;
      applyAppearance(state.theme==='dark');
      renderCustomTagsSettings();
      renderDetailAndTaskPrefs();
      $('database-error').classList.add('hidden');
      $('qr-overlay').classList.add('hidden');
      $('confirm-modal').classList.add('hidden');
      $('search-input').value='';
      state.query='';state.mode='all';state.advanced=emptyAdvanced();state.detailId=null;state.scroll=0;
      clearResultContext();
      updateStats(stats);
      updateFilters();
      updateAdvancedUI();
      historyRows=(Array.isArray(data.history)?data.history:[]).slice(0,50);
      syncRecentFromHistoryRows(historyRows);
      renderHistory();
      const isr=data.initialSearch||{};
      currentRows=Array.isArray(isr.items)?isr.items:[];
      total=Number(isr.total!=null?isr.total:currentRows.length);
      more=isr.hasMore!=null?!!isr.hasMore:currentRows.length<total;
      loading=false;
      renderRows();
      refreshNativeSettings();
      if(!state.onboardingV31Done)openOnboarding();
      window.onScanAvailable();
      scheduleDeferredInit();
      return;
    }
    if(event.type==='state'){if(event.error){stateLoaded=true;initialState={};toast(String(event.error))}else{initialState=data&&typeof data==='object'?data:{};stateLoaded=true}finishInitialization();return}
    if(event.type==='switchDatabase'){if(id!==latestSwitch)return;switching=false;$('switch-modal').classList.add('hidden');if(event.error||!validStats(data)){toast(String(event.error||'切换未完成，请重试'));refreshStats();refreshDatabases();resumeCurrentView();return}invalidate();resetForDatabase(data);refreshDatabases();search(false);refreshHistory();toast('已切换到 '+(data.databaseName||data.source||'所选数据库'));return}
    if(event.type==='renameDatabase'){if(id!==latestRename)return;if(event.error||!validStats(data)){toast(String(event.error||'重命名失败，请重试'));return}if(String(data.databaseId)===state.databaseId)updateStats(data);refreshDatabases();toast('数据库名称已更新');return}
    if(event.type==='deleteDatabase'){if(id!==latestDelete)return;switching=false;$('switch-modal').classList.add('hidden');if(event.error||!validStats(data)){toast(String(event.error||'删除未完成，请重试'));refreshStats();refreshDatabases();resumeCurrentView();return}invalidate();if(String(data.databaseId)!==state.databaseId||meta.deletedDatabaseId===state.databaseId){resetForDatabase(data);search(false);refreshHistory()}else{updateStats(data);resumeCurrentView();save()}refreshDatabases();toast(data.databaseId?'数据库已删除，其他资料继续保留':'数据库已删除，可随时导入 CSV 或 Excel');return}
    if(event.type==='stats'){if(id!==latestStats)return;if(event.error||!validStats(data)){const message=String(event.error||'无法打开数据库，请重新读取');if(meta.afterImport){importing=false;pendingImport=false;$('import-modal').classList.add('hidden');invalidate();state.databaseId='';ready=false;currentRows=[];historyRows=[];$('detail').classList.add('hidden')}showDatabaseError(message);toast(message);return}$('database-error').classList.add('hidden');if(meta.afterImport&&pendingImport){importing=false;pendingImport=false;ready=true;stateLoaded=true;statsLoaded=true;$('import-modal').classList.add('hidden');invalidate();resetForDatabase(data);switchTab('query');search(false);refreshHistory();refreshDatabases();toast('导入完成，已保留其他数据库');return}if(ready&&data.databaseId!==state.databaseId){invalidate();resetForDatabase(data);search(false);refreshHistory();refreshDatabases()}else updateStats(data);statsLoaded=true;finishInitialization();return}
    if(event.type==='databases'){if(id!==latestDatabases)return;if(event.error){showDatabaseError(String(event.error));return}renderDatabases(Array.isArray(data)?data:(data&&data.items||[]));return}
    if(event.type==='notesMigrated'){if(id!==latestMigrate)return;if(event.error){toast(String(event.error));return}const m=Number(data&&data.migrated||0),s=Number(data&&data.skipped||0),u=Number(data&&data.unmatched||0);toast('已迁移 '+m+' 条备注'+(s?'，跳过 '+s+' 条已有备注':'')+(u?'，未匹配 '+u+' 条':''));refreshStats();refreshDiagnostics();refreshDatabases();search(false);return}
    if(meta.databaseId!==state.databaseId)return;
    if(event.type==='diagnostics'){if(id!==latestDiagnostics)return;if(!event.error)diagnosticsData=data||null;renderDiagnostics(diagnosticsData);return}
    if(event.type==='presets'){if(id!==latestPresets)return;if(!event.error&&Array.isArray(data)){filterPresets=data;renderFilterPresets();}return}
    if(event.type==='advCount'){if(id!==latestAdvCount||$('advanced-modal').classList.contains('hidden'))return;if(!event.error&&data&&data.total!=null){advPreviewTotal=Number(data.total);updateAdvancedCountLabel();}return}
    if(event.type==='suggest'){if(id!==latestSuggest||$('advanced-modal').classList.contains('hidden'))return;if(!activeSuggest||activeSuggest.position!==meta.position||activeSuggest.fieldIndex!==meta.fieldIndex||activeSuggest.query!==meta.query)return;if(event.error){activeSuggest.loading=false;activeSuggest.items=[];activeSuggest.totalMatches=0;renderAdvancedSuggest();return}activeSuggest.loading=false;activeSuggest.items=Array.isArray(data&&data.items)?data.items:[];activeSuggest.totalMatches=Number(data&&data.totalMatches!=null?data.totalMatches:activeSuggest.items.length);activeSuggest.activeIndex=-1;renderAdvancedSuggest();return}
    if(event.type==='batchScan'){if(id!==latestSearch)return;loading=false;if(event.error){toast(String(event.error));return}currentRows=Array.isArray(data&&data.items)?data.items:[];total=Number(data&&data.total!=null?data.total:currentRows.length);more=false;resultContext={matchType:'batch',boxAsset:'',totalScanned:Number(data&&data.totalScanned||0),matchedBoxes:Array.isArray(data&&data.matchedBoxes)?data.matchedBoxes:[],boxAudits:Array.isArray(data&&data.boxAudits)?data.boxAudits:[],unmatched:Array.isArray(data&&data.unmatched)?data.unmatched:[]};renderRows();$('results-scroll').scrollTop=0;if(nativeSettings.scanTtsEnabled!==false&&total>0)native('speakScanResult',['连续扫码匹配'+total+'户']);if(!lastBatchFromPhoto&&currentRows.length>0){const boxes=resultContext.matchedBoxes||[];if(boxes.length>0)send('recordLiveScanFootprint',['',String(boxes[0].boxAsset||boxes[0])]);else{const top=normalize(currentRows[0]);send('recordLiveScanFootprint',[top.asset||'',top.boxAsset||'']);}}if(!lastBatchFromPhoto&&nativeSettings.autoScanGps!==false){const boxes=resultContext.matchedBoxes||[];if(boxes.length>0)boxes.slice(0,3).forEach(b=>send('autoRecordScanLocationFull',[String(b.boxAsset||b),'','','表箱']));else if(currentRows.length>0){const top=normalize(currentRows[0]);const locKey=top.boxAsset||(top.asset?('meter:'+top.asset):'');if(locKey)send('autoRecordScanLocationFull',[locKey,top.account||'',top.asset||'',top.boxAsset?'表箱':'电表']);}}return}
    if(event.type==='otherDbMatches'){if(id!==latestOtherDb)return;const box=$('other-db-results');if(!box)return;const items=Array.isArray(data)?data:[];if(!items.length){box.classList.add('hidden');box.innerHTML='';return}box.innerHTML='<div class="other-db-title">其他本机历史库中发现匹配：</div>'+items.map(it=>'<button type="button" class="other-db-chip" data-switch-db="'+esc(it.databaseId)+'"><strong>'+esc(it.databaseName)+'</strong><span>找到 '+Number(it.count||0)+' 条'+(it.sampleName?'（如 '+esc(it.sampleName)+'）':'')+'</span><em>切换查看 ›</em></button>').join('');box.classList.remove('hidden');box.querySelectorAll('[data-switch-db]').forEach(btn=>btn.onclick=()=>{const targetId=btn.dataset.switchDb;if(!targetId||busy())return;switching=true;$('switch-modal').classList.remove('hidden');latestSwitch=send('switchDatabase',[targetId]);});return}
    if(event.type==='diffResult'){if(id!==latestDiff)return;if(event.error){$('diff-summary').innerHTML='<span class="error-note">'+esc(event.error)+'</span>';return}diffData=data||{};renderDiffModal();return}
    if(event.type==='search'){if(meta&&meta.tailPreview){const pv=$('tail-pad-preview');if(!pv||id!==latestTailPreview)return;if(event.error){pv.textContent='预览失败';return}const rows=Array.isArray(data&&data.items)?data.items:[],cnt=Number(data&&data.total||0);if(cnt===0)pv.textContent='当前库未命中此尾号';else if(cnt===1)pv.textContent='命中 1 户：'+normalize(rows[0]).name;else pv.textContent='命中 '+cnt+' 户（点下方「立即查表」查看）';return}if(id!==latestSearch||meta.query!==state.query.trim()||meta.mode!==state.mode||(meta.advanced||'')!==currentSearchAdvancedKey(state.query.trim()))return;clearTimeout(spinnerTimer);loading=false;if(!meta.append)clearResultContext();if(event.error){$('results').innerHTML='<div class="error-note">'+esc(event.error)+'<button id="retry-search">重新查询</button></div>';$('retry-search').onclick=()=>search(false);return}const rows=Array.isArray(data)?data:(data&&(data.items||data.rows||data.results)||[]);currentRows=meta.append?currentRows.concat(rows):rows;total=Number(data&&data.total!=null?data.total:currentRows.length);more=data&&data.hasMore!=null?!!data.hasMore:currentRows.length<total;if(!meta.append||data&&Object.prototype.hasOwnProperty.call(data,'matchType'))resultContext={matchType:data&&data.matchType||'',boxAsset:data&&data.boxAsset||'',totalScanned:0,matchedBoxes:[],unmatched:[]};renderRows();clearTimeout(recentSettleTimer);if(!meta.append&&meta.query&&total>0&&!isComposing){recentSettleTimer=setTimeout(()=>{if(state.query.trim()===meta.query&&!isComposing)pushRecentQuery(meta.query,meta.mode);},950);}if(!meta.append&&state.mode==='scan'&&nativeSettings.scanTtsEnabled!==false){if(resultContext.matchType==='box'&&resultContext.boxAsset)native('speakScanResult',['表箱共'+total+'块电表']);else if(currentRows.length>0){const top=normalize(currentRows[0]);const speech=buildScanTtsText(top,currentRows[0]);if(speech)native('speakScanResult',[speech]);}else if(state.query.trim())native('speakScanResult',['当前库未找到']);}if(!meta.append&&state.mode==='scan'&&!lastScanFromPhoto){if(resultContext.matchType==='box'&&resultContext.boxAsset)send('recordLiveScanFootprint',['',resultContext.boxAsset]);else if(currentRows.length>0){const top=normalize(currentRows[0]);send('recordLiveScanFootprint',[top.asset||'',top.boxAsset||'']);}}if(!meta.append&&state.mode==='scan'&&nativeSettings.autoScanGps!==false&&!lastScanFromPhoto){if(resultContext.matchType==='box'&&resultContext.boxAsset)send('autoRecordScanLocationFull',[resultContext.boxAsset,'','','表箱']);else if(currentRows.length>0){const top=normalize(currentRows[0]);const locKey=top.boxAsset||(top.asset?('meter:'+top.asset):'');if(locKey)send('autoRecordScanLocationFull',[locKey,top.account||'',top.asset||'',top.boxAsset?'表箱':'电表']);}}if(resultContext.matchType==='box'&&more&&currentRows.length<600){const nextGeneration=generation,nextQuery=state.query,nextDatabase=state.databaseId;setTimeout(()=>{if(nextGeneration===generation&&nextQuery===state.query&&nextDatabase===state.databaseId&&!busy())search(true)},0);}if(restoreScroll!==null){const target=restoreScroll;restoreScroll=null;requestAnimationFrame(()=>$('results-scroll').scrollTop=target)}return}
    if(event.type==='noteSaved'){if(id!==latestNote)return;closeNoteModal();if(event.error||!data){toast(String(event.error||'保存备注失败'));return}if(state.detailId&&String(state.detailId)===String(data.id))renderDetail(data);const hitIdx=currentRows.findIndex(x=>String(x.id)===String(data.id));if(hitIdx>=0){currentRows[hitIdx]=Object.assign({},currentRows[hitIdx],{noteRemark:data.noteRemark||'',notePhone:data.notePhone||'',noteStatus:data.noteStatus||''});renderRows();}toast('本地备注已保存');scheduleAutoWebDavSync();return}
    if(event.type==='detail'){if(id!==latestDetail||!state.detailId)return;if(event.error||!data){$('detail-content').innerHTML='<div class="empty"><div class="empty-icon">'+icon('user')+'</div><h3>暂时无法打开这条记录</h3><p>'+esc(event.error||'数据库可能已经更新，请重新查询。')+'</p></div>';return}renderDetail(data);return}
    if(event.error){toast(String(event.error));return}
    if(event.type==='history'){if(id!==latestHistory)return;historyRows=(Array.isArray(data)?data:(data&&(data.rows||data.items)||[])).slice(0,50);syncRecentFromHistoryRows(historyRows);renderHistory();return}
    if(event.type==='clearHistory'){historyRows=[];clearRecentQueries();renderHistory();toast('当前数据库的最近查询已清空');return}
  };
  window.NativeResult=function(response){try{handleNativeResult(response)}finally{flushAppOpened();drainPendingBarcode();drainPendingBatch()}};
  window.onAppOpened=function(token){const opening=token==null?'':String(token);if(opening&&opening===lastAppOpenToken)return;if(opening)lastAppOpenToken=opening;showFreshHome()};
  window.onNativeReady=function(){if(initializing)return;initializing=true;if(window.Android&&typeof window.Android.bootstrapHome==='function'){send('bootstrapHome',[])}else{send('loadState');refreshStats()}};
  window.onScanAvailable=function(){if(ready&&!busy()){if(pendingBarcode)drainPendingBarcode();else if(Array.isArray(pendingBatch)&&pendingBatch.length)drainPendingBatch();else native('consumeScan')}};
  window.persistState=function(){if(state.query.trim()&&total>0)pushRecentQuery(state.query,state.mode);state.scroll=$('results-scroll').scrollTop;saveNow()};
  window.onAfterDial=function(){if(state.dialNudge&&!$('detail').classList.contains('hidden')&&currentDetail){dialNudgeActive=true;renderDetail(currentDetail);}};
  window.handleBack=function(){if(busy())return true;if(!$('confirm-modal').classList.contains('hidden')){$('confirm-modal').classList.add('hidden');return true}if(!$('input-modal').classList.contains('hidden')){closeInputModal();return true}if($('survey-more-menu')&&!$('survey-more-menu').classList.contains('hidden')){$('survey-more-menu').classList.add('hidden');if($('survey-more-btn'))$('survey-more-btn').setAttribute('aria-expanded','false');return true}if($('sv-trash-modal')&&!$('sv-trash-modal').classList.contains('hidden')){$('sv-trash-modal').classList.add('hidden');return true}if($('sv-leave-modal')&&!$('sv-leave-modal').classList.contains('hidden')){$('sv-leave-modal').classList.add('hidden');return true}if($('sv-collab-modal')&&!$('sv-collab-modal').classList.contains('hidden')){$('sv-collab-modal').classList.add('hidden');return true}if($('sv-area-pick-modal')&&!$('sv-area-pick-modal').classList.contains('hidden')){$('sv-area-pick-modal').classList.add('hidden');return true}if($('sv-missing-modal')&&!$('sv-missing-modal').classList.contains('hidden')){$('sv-missing-modal').classList.add('hidden');return true}if($('pin-tuner-modal')&&!$('pin-tuner-modal').classList.contains('hidden')){$('pin-tuner-modal').classList.add('hidden');return true}if($('gnss-modal')&&!$('gnss-modal').classList.contains('hidden')){cancelGnssModal();return true}if($('survey-slot-modal')&&!$('survey-slot-modal').classList.contains('hidden')){$('survey-slot-modal').classList.add('hidden');return true}if($('ovital-modal')&&!$('ovital-modal').classList.contains('hidden')){$('ovital-modal').classList.add('hidden');return true}if($('cat-tags-modal')&&!$('cat-tags-modal').classList.contains('hidden')){$('cat-tags-modal').classList.add('hidden');return true}if($('task-add-modal')&&!$('task-add-modal').classList.contains('hidden')){$('task-add-modal').classList.add('hidden');return true}if($('detail-copy-menu')&&!$('detail-copy-menu').classList.contains('hidden')){$('detail-copy-menu').classList.add('hidden');if($('detail-copy-toggle'))$('detail-copy-toggle').setAttribute('aria-expanded','false');return true}if($('detail-more-menu')&&!$('detail-more-menu').classList.contains('hidden')){$('detail-more-menu').classList.add('hidden');if($('detail-more-btn'))$('detail-more-btn').setAttribute('aria-expanded','false');return true}if($('box-photo-overlay')&&!$('box-photo-overlay').classList.contains('hidden')){$('box-photo-overlay').classList.add('hidden');return true}if($('photo-overlay')&&!$('photo-overlay').classList.contains('hidden')){$('photo-overlay').classList.add('hidden');return true}if($('field-edit-modal')&&!$('field-edit-modal').classList.contains('hidden')){$('field-edit-modal').classList.add('hidden');activeFieldEdit=null;return true}if($('box-profile-modal')&&!$('box-profile-modal').classList.contains('hidden')){$('box-profile-modal').classList.add('hidden');return true}if($('tail-keypad-modal')&&!$('tail-keypad-modal').classList.contains('hidden')){$('tail-keypad-modal').classList.add('hidden');return true}if($('sms-template-modal')&&!$('sms-template-modal').classList.contains('hidden')){$('sms-template-modal').classList.add('hidden');return true}if($('area-stats-modal')&&!$('area-stats-modal').classList.contains('hidden')){$('area-stats-modal').classList.add('hidden');return true}if($('snapshots-modal')&&!$('snapshots-modal').classList.contains('hidden')){$('snapshots-modal').classList.add('hidden');return true}if($('task-import-modal')&&!$('task-import-modal').classList.contains('hidden')){$('task-import-modal').classList.add('hidden');return true}if($('nearby-modal')&&!$('nearby-modal').classList.contains('hidden')){$('nearby-modal').classList.add('hidden');return true}if($('runtime-logs-modal')&&!$('runtime-logs-modal').classList.contains('hidden')){$('runtime-logs-modal').classList.add('hidden');return true}if($('net-status-modal')&&!$('net-status-modal').classList.contains('hidden')){$('net-status-modal').classList.add('hidden');return true}if($('privacy-modal')&&!$('privacy-modal').classList.contains('hidden')){$('privacy-modal').classList.add('hidden');return true}if($('tasks-modal')&&!$('tasks-modal').classList.contains('hidden')){$('tasks-modal').classList.add('hidden');return true}if($('onboarding-modal')&&!$('onboarding-modal').classList.contains('hidden')){finishOnboarding();return true}if($('diff-modal')&&!$('diff-modal').classList.contains('hidden')){$('diff-modal').classList.add('hidden');return true}if(!$('migrate-modal').classList.contains('hidden')){closeMigrateModal();return true}if(!$('note-modal').classList.contains('hidden')){closeNoteModal();return true}if(!$('input-modal').classList.contains('hidden')){closeInputModal();return true}if(!$('advanced-modal').classList.contains('hidden')){closeAdvanced(false);return true}if(!$('qr-overlay').classList.contains('hidden')){$('qr-overlay').classList.add('hidden');return true;}if(!$('confirm-modal').classList.contains('hidden')){$('confirm-modal').classList.add('hidden');return true}if(!$('detail').classList.contains('hidden')){closeDetail();return true}if($('view-survey')&&!$('view-survey').classList.contains('hidden')){handleSurveyBack();return true}if(state.tab!=='query'){if(state.tab==='settings'&&$('settings-cmdk-input')&&$('settings-cmdk-input').value.trim()){$('settings-cmdk-input').value='';syncSettingsView();return true}if(state.tab==='settings'&&activeSettingsCat){activeSettingsCat='';syncSettingsView();return true}switchTab('query');return true}if(state.query.trim()){if(total>0)pushRecentQuery(state.query,state.mode);state.query='';if(state.mode==='scan'||state.mode==='boxExact')state.mode='all';$('search-input').value='';searchInputFocused=false;$('search-input').blur();updateFilters();search(false);return true}window.persistState();return false};
  $('search-input').value=state.query;updateFilters();switchTab(state.tab);
  $('search-input').addEventListener('compositionstart',()=>{isComposing=true});
  $('search-input').addEventListener('compositionend',e=>{isComposing=false;state.query=e.target.value;queueSearch()});
  $('search-input').addEventListener('focus',()=>{searchInputFocused=true;$('app').classList.add('kbd-open');renderQuickHistoryBar()});
  $('search-input').addEventListener('blur',()=>{if(state.query.trim()&&total>0&&!isComposing)pushRecentQuery(state.query,state.mode);setTimeout(()=>{searchInputFocused=(document.activeElement===$('search-input'));if(!searchInputFocused)$('app').classList.remove('kbd-open');renderQuickHistoryBar()},120)});
  $('search-input').addEventListener('input',e=>{state.query=e.target.value;queueSearch()});$('search-form').onsubmit=e=>{e.preventDefault();submit()};$('clear-search').onclick=()=>{if(state.query.trim()&&total>0)pushRecentQuery(state.query,state.mode);state.query='';$('search-input').value='';queueSearch();$('search-input').focus()};
  function openConfirmDialog(title,desc,confirmText,onConfirm){
    confirmHandler=onConfirm;
    $('confirm-title').textContent=title;
    $('confirm-modal').querySelector('p').innerHTML=desc;
    $('confirm-clear').textContent=confirmText||'确认';
    $('confirm-modal').classList.remove('hidden');
    $('confirm-cancel').focus();
  }
  function resetAllDefaults(){
    state.theme='light';state.skin='cobalt';state.highContrast=false;state.fontScale='normal';state.fontScaleUserSet=true;state.autoCollapse=true;state.defaultAllFields=false;state.dialNudge=true;state.boxFlipRows=true;state.boxFlipRowsUserSet=false;state.surveyStrictPrefix=false;
    dialNudgeActive=false;
    applyAppearance(true);
    updateFilters();
    updateAdvancedUI();
    save();
    send('resetNativeSettings',[]);
    toast('已恢复默认外观与扫码反馈设置');
  }
  function toggleHighContrast(){state.highContrast=!state.highContrast;applyAppearance(false);save();toast(state.highContrast?'已开启户外强光高对比模式':'已恢复标准对比度');}
  $('setting-theme').onclick=toggleTheme;
  if($('quick-theme-btn'))$('quick-theme-btn').onclick=toggleTheme;
  if($('setting-high-contrast'))$('setting-high-contrast').onclick=toggleHighContrast;
  if($('quick-contrast-btn'))$('quick-contrast-btn').onclick=toggleHighContrast;
  document.querySelectorAll('[data-skin-choice]').forEach(btn=>btn.onclick=()=>setSkin(btn.dataset.skinChoice));
  if($('setting-survey-prefix'))$('setting-survey-prefix').onclick=()=>{state.surveyStrictPrefix=!state.surveyStrictPrefix;syncSettingsUI();save();toast(state.surveyStrictPrefix?'建档严格前缀校验已开启':'建档严格前缀校验已关闭');};
  if($('jump-task-tags-btn'))$('jump-task-tags-btn').onclick=()=>jumpToSetting('display','ui-customizer-group','taskTags');
  if($('open-baidu-ocr-settings'))$('open-baidu-ocr-settings').onclick=()=>native('openMeterCheck',['__settings__',state.databaseId||'']);
  if($('net-status-pill'))$('net-status-pill').onclick=openNetStatusModal;
  if($('net-status-close'))$('net-status-close').onclick=()=>$('net-status-modal').classList.add('hidden');
  if($('net-status-modal'))$('net-status-modal').addEventListener('click',e=>{if(e.target===$('net-status-modal'))$('net-status-modal').classList.add('hidden');});
  if($('net-go-webdav'))$('net-go-webdav').onclick=()=>jumpToSetting('sync','set-group-webdav');
  if($('net-go-amap'))$('net-go-amap').onclick=()=>jumpToSetting('services','set-group-amap');
  if($('net-go-baidu'))$('net-go-baidu').onclick=()=>jumpToSetting('services','set-group-baidu');
  window.addEventListener('resize',renderNetStatusPill);
  if($('setting-closeup-zoom'))$('setting-closeup-zoom').onclick=()=>{const next=!nativeSettings.scanCloseupZoom;updateNativeSetting({scanCloseupZoom:next});toast(next?'近距扫码默认启用 2× 防虚焦':'近距扫码恢复默认 1× 视角');};
  document.querySelectorAll('[data-font-choice]').forEach(btn=>btn.onclick=()=>setFontScale(btn.dataset.fontChoice));
  $('setting-auto-collapse').onclick=()=>{state.autoCollapse=!state.autoCollapse;if(!state.autoCollapse)setHomeChromeCollapsed(false,true);syncSettingsUI();save();toast(state.autoCollapse?'已开启上滑自动收起搜索框':'搜索栏将始终固定在首页顶部');};
  $('setting-beep').onclick=()=>{const next=!(nativeSettings.scanBeepEnabled!==false);updateNativeSetting({scanBeepEnabled:next});toast(next?'已开启扫码提示音':'已关闭扫码提示音');};
  document.querySelectorAll('[data-audio-stream]').forEach(btn=>btn.onclick=()=>{const stream=btn.dataset.audioStream==='alarm'?'alarm':'media';updateNativeSetting({scanAudioStream:stream});toast(stream==='alarm'?'提示音通道：闹钟强提醒（静音外放）':'提示音通道：跟随媒体音量');});
  $('switch-alarm-stream').onclick=()=>{updateNativeSetting({scanAudioStream:'alarm'});toast('已切换到闹钟强提醒通道，点击下方试听验证');};
  document.querySelectorAll('[data-sound-loud]').forEach(btn=>btn.onclick=()=>{const loud=btn.dataset.soundLoud==='true';updateNativeSetting({scanSoundLoud:loud});toast(loud?'提示音已设为：户外洪亮':'提示音已设为：标准清晰');});
  $('test-scan-sound').onclick=()=>{const box=$('sound-test-status');if(box){box.classList.remove('hidden');box.textContent='正在检测并播放成功提示音…';}send('testScanSound',[nativeSettings.scanSoundLoud!==false,false,nativeSettings.scanVibrateEnabled!==false]);};
  $('test-dup-sound').onclick=()=>{const box=$('sound-test-status');if(box){box.classList.remove('hidden');box.textContent='正在检测并播放重码提示音…';}send('testScanSound',[nativeSettings.scanSoundLoud!==false,true,nativeSettings.scanVibrateEnabled!==false]);};
  $('setting-vibrate').onclick=()=>{const next=!(nativeSettings.scanVibrateEnabled!==false);updateNativeSetting({scanVibrateEnabled:next});toast(next?'已开启扫码震动反馈':'已关闭扫码震动反馈');};
  if($('setting-scan-tts'))$('setting-scan-tts').onclick=()=>{const next=!(nativeSettings.scanTtsEnabled!==false);updateNativeSetting({scanTtsEnabled:next});toast(next?'已开启扫码语音播报核对':'已关闭扫码语音播报');};
  document.querySelectorAll('[data-tts-field]').forEach(btn=>btn.onclick=()=>{
    const key=btn.dataset.ttsField,set=getTtsFieldSet();
    if(set.has(key)){if(set.size<=1){toast('至少保留一项播报内容');return}set.delete(key);}else set.add(key);
    const nextCsv=TTS_FIELD_ORDER.filter(k=>set.has(k)).join(',');
    updateNativeSetting({scanTtsFields:nextCsv});
  });
  document.querySelectorAll('[data-tts-tail]').forEach(btn=>btn.onclick=()=>{
    const len=Number(btn.dataset.ttsTail||5);
    updateNativeSetting({scanTtsTailLen:len});
    toast('尾号播报已设为后 '+len+' 位');
  });
  if($('test-scan-tts'))$('test-scan-tts').onclick=()=>{
    const sample=buildScanTtsText({name:'示例住户01',asset:'0000000000000000010001',account:'000100000001',area:'示例东一变',boxRow:'1',boxColumn:'1'},{noteStatus:'issue'});
    if(!sample){toast('请先选择至少一项播报内容');return}
    native('speakScanResult',[sample]);
    toast('已试听：'+sample);
  };
  if($('save-amap-key'))$('save-amap-key').onclick=()=>{const val=String($('amap-key-input').value||'').trim();if(!val){toast('请先粘贴您的高德 Web 服务 API Key');return}send('saveAmapKey',[val]);};
  if($('test-amap-key'))$('test-amap-key').onclick=()=>{const val=String($('amap-key-input').value||'').trim();if($('amap-key-status'))$('amap-key-status').textContent='正在测试高德 Web 服务连通性…';send('testAmapKey',[val]);};
  if($('copy-amap-key'))$('copy-amap-key').onclick=()=>{const val=String(($('amap-key-input')&&$('amap-key-input').value)||nativeSettings.amapKey||'').trim();if(!val){toast('尚未填写或保存高德 Key');return}copy(val,'已复制高德 Web 服务 Key');};
  if($('clear-amap-key'))$('clear-amap-key').onclick=()=>send('saveAmapKey',['']);
  $('setting-default-torch').onclick=()=>{const next=!nativeSettings.scanDefaultTorch;updateNativeSetting({scanDefaultTorch:next});toast(next?'进扫码将自动开启补光灯':'进扫码改为手动开启补光灯');};
  document.querySelectorAll('[data-cooldown]').forEach(btn=>btn.onclick=()=>{const ms=Number(btn.dataset.cooldown||1800);updateNativeSetting({batchCooldownMs:ms});toast('连扫防重冷却已设为 '+(ms/1000).toFixed(1)+' 秒');});
  $('setting-default-all').onclick=()=>{state.defaultAllFields=!state.defaultAllFields;syncSettingsUI();updateAdvancedUI();save();toast(state.defaultAllFields?'已设为默认搜索全部字段':'已恢复默认搜索核心字段');};
  $('setting-dial-nudge').onclick=()=>{state.dialNudge=!state.dialNudge;if(!state.dialNudge)dialNudgeActive=false;syncSettingsUI();save();toast(state.dialNudge?'已开启拨号后备注提醒':'已关闭拨号后备注提醒');};
  $('setting-preserve-bg').onclick=()=>{const next=!(nativeSettings.preserveOnBackground!==false);updateNativeSetting({preserveOnBackground:next});toast(next?'切后台/锁屏回来将保留当前查看页面':'切回桌面或锁屏再进将回到空首页');};
  let autoSyncTimer=0;
  function scheduleAutoWebDavSync(){
    if(!nativeSettings.webDavConfigured||nativeSettings.webDavAutoSync===false)return;
    clearTimeout(autoSyncTimer);
    autoSyncTimer=setTimeout(()=>send('syncWebDavNow',[state.databaseId]),5000);
  }
  if($('setting-auto-scan-gps'))$('setting-auto-scan-gps').onclick=()=>{const next=!(nativeSettings.autoScanGps!==false);updateNativeSetting({autoScanGps:next});toast(next?'已开启扫码命中自动记录 GPS':'已关闭扫码自动记录 GPS');};
  if($('setting-webdav-auto'))$('setting-webdav-auto').onclick=()=>{const next=!(nativeSettings.webDavAutoSync!==false);updateNativeSetting({webDavAutoSync:next});toast(next?'已开启后台自动同步':'已改为手动点“立即同步”');};
  function packTeamBundleFromUi(){
    if(!nativeSettings.webDavConfigured){toast('请先在【设置 → 数据分享与班组同步】配置或扫码导入坚果云');return}
    const uiJson=JSON.stringify({
      theme:state.theme,
      skin:normalizeSkin(state.skin),
      highContrast:!!state.highContrast,
      fontScale:state.fontScale,
      autoCollapse:!!state.autoCollapse,
      defaultAllFields:!!state.defaultAllFields,
      dialNudge:!!state.dialNudge,
      customFieldTags:getCustomTags(),
      customTaskTags:getCustomTaskTags(),
      surveySpecs:getSurveySpecs(),
      surveyBoxTags:getSurveyBoxTagPool(),
      surveySlotTags:getSurveySlotTagPool(),
      surveyStrictPrefix:!!state.surveyStrictPrefix
    });
    send('packAndUploadTeamBundleWithUi',[state.databaseId,uiJson]);
  }
  function toggleBundleQrPanel(panelId,imgId){
    if(!nativeSettings.webDavConfigured){toast('请先在【设置 → 数据分享与班组同步】配置或扫码导入坚果云');return}
    const p=$(panelId),img=$(imgId);
    if(!p||!img)return;
    const hide=p.classList.toggle('hidden');
    if(!hide)img.src='https://tongshi.local/bundle-qr.png?t='+Date.now();
  }
  if($('scan-webdav-qr'))$('scan-webdav-qr').onclick=()=>native('scanWebDavConfigQr',[]);
  if($('data-scan-bundle-btn'))$('data-scan-bundle-btn').onclick=()=>native('scanWebDavConfigQr',[]);
  if($('set-scan-bundle-btn'))$('set-scan-bundle-btn').onclick=()=>native('scanWebDavConfigQr',[]);
  if($('data-pack-bundle-btn'))$('data-pack-bundle-btn').onclick=packTeamBundleFromUi;
  if($('set-pack-bundle-btn'))$('set-pack-bundle-btn').onclick=packTeamBundleFromUi;
  if($('data-show-bundle-qr'))$('data-show-bundle-qr').onclick=()=>toggleBundleQrPanel('bundle-qr-panel','bundle-qr-img');
  if($('set-show-bundle-qr'))$('set-show-bundle-qr').onclick=()=>toggleBundleQrPanel('set-bundle-qr-panel','set-bundle-qr-img');
  if($('webdav-author'))$('webdav-author').onchange=()=>send('setWebDavAuthor',[String($('webdav-author').value||'').trim()]);
  if($('save-webdav-btn'))$('save-webdav-btn').onclick=()=>{
    if($('webdav-author'))send('setWebDavAuthor',[String($('webdav-author').value||'').trim()]);
    const url=String($('webdav-url').value||'').trim();
    const user=String($('webdav-user').value||'').trim();
    const pass=String($('webdav-pass').value||'').trim();
    const key=String($('webdav-key').value||'').trim();
    if(!url||!user){toast('请填写 WebDAV 地址与账号');return}
    if($('webdav-status'))$('webdav-status').textContent='正在验证坚果云 / WebDAV 连接…';
    send('saveWebDavConfig',[url,user,pass,key,nativeSettings.webDavAutoSync!==false]);
  };
  if($('sync-webdav-now'))$('sync-webdav-now').onclick=()=>{
    if(!nativeSettings.webDavConfigured){toast('请先配置并保存坚果云同步信息');return}
    toast('正在与坚果云加密同步…');
    send('syncWebDavNow',[state.databaseId]);
  };
  if($('show-webdav-qr'))$('show-webdav-qr').onclick=()=>{
    if(!nativeSettings.webDavConfigured){toast('请先配置并保存坚果云同步信息');return}
    const panel=$('webdav-qr-panel'),img=$('webdav-qr-img');
    if(!panel||!img)return;
    const hide=panel.classList.toggle('hidden');
    if(!hide)img.src='https://tongshi.local/sync-qr.png?t='+Date.now();
  };
  if($('clear-webdav-btn'))$('clear-webdav-btn').onclick=()=>{
    if($('webdav-url'))$('webdav-url').value='';
    if($('webdav-user'))$('webdav-user').value='';
    if($('webdav-pass'))$('webdav-pass').value='';
    if($('webdav-key'))$('webdav-key').value='';
    if($('webdav-qr-panel'))$('webdav-qr-panel').classList.add('hidden');
    send('clearWebDavConfig',[]);
    toast('已清空班组云同步配置');
  };
  $('copy-box-summary').onclick=()=>{
    if(!resultContext.boxAsset||!currentRows.length)return;
    const rows=currentRows.map((raw,idx)=>{const r=normalize(raw);return {r,idx,row:coordinateNumber(r.boxRow)||99999,col:coordinateNumber(r.boxColumn)||99999};})
      .sort((a,b)=>a.row-b.row||a.col-b.col||a.idx-b.idx);
    const lines=['表箱资产号：'+resultContext.boxAsset+'（共 '+total+' 块电表'+(more?'，当前已载入 '+rows.length+' 块':'')+'）'];
    rows.forEach((entry,n)=>{
      const r=entry.r,tail=r.asset?Array.from(r.asset).slice(-5).join(''):'未填';
      lines.push((n+1)+'. '+boxPosition(r)+' | '+r.name+' | 户号 '+(r.account||'—')+' | 表尾 '+tail);
    });
    copy(lines.join('\n'),'整箱清单已复制');
  };
  if($('export-template-csv'))$('export-template-csv').onclick=()=>{if(!ready||busy()||!state.databaseId)return;native('exportCsv',[state.databaseId]);};
  if($('setting-auto-update'))$('setting-auto-update').onclick=()=>{const next=!(nativeSettings.autoCheckUpdate!==false);updateNativeSetting({autoCheckUpdate:next});toast(next?'已开启启动自动检查新版本':'已关闭自动检查更新（仍可手动检查）');};
  if($('check-update-now'))$('check-update-now').onclick=()=>{const box=$('update-check-status');if(box){box.classList.remove('hidden');box.textContent='正在检查最新版本…';}send('checkUpdate',[]);};
  if($('open-pgyer-page'))$('open-pgyer-page').onclick=()=>native('openPgyerPage');
  function updateOnboardingSlide(){
    document.querySelectorAll('#onboarding-slides .onboarding-slide').forEach(el=>el.classList.toggle('active',Number(el.dataset.slide)===onboardingSlide));
    document.querySelectorAll('#onboarding-dots .dot').forEach((el,i)=>el.classList.toggle('active',i===onboardingSlide));
    const nextBtn=$('onboarding-next');if(nextBtn)nextBtn.textContent=onboardingSlide>=2?'开始使用':'下一步';
  }
  function openOnboarding(){onboardingSlide=0;updateOnboardingSlide();if($('onboarding-modal'))$('onboarding-modal').classList.remove('hidden');}
  function finishOnboarding(){if($('onboarding-modal'))$('onboarding-modal').classList.add('hidden');if(!state.onboardingV31Done){state.onboardingV31Done=true;save();}}
  window.openPrivacyModal=function(){if($('privacy-modal'))$('privacy-modal').classList.remove('hidden');};
  let activeCustTab='home';
  function openCatTagsModal(raw){
    if(!raw||!state.databaseId)return;
    const host=$('cat-tags-modal-chips');
    if(!host)return;
    const autoArr=Array.isArray(raw.autoTags)?raw.autoTags.filter(k=>k!=='three'):[];
    const manArr=Array.isArray(raw.manualTags)?raw.manualTags.filter(k=>k!=='three'):[];
    const keys=['pv','ev','irrig','shop','pub'];
    const draw=()=>{
      host.innerHTML=keys.map(k=>{
        const isAuto=autoArr.includes(k),isMan=(raw.manualTags||[]).includes(k);
        return '<button type="button" class="ts-cat-btn'+(isAuto?' auto':'')+(isMan?' active':'')+'" data-modal-cat="'+k+'">'+esc(CAT_META[k].label)+(isAuto&&!isMan?' ·库':'')+'</button>';
      }).join('');
      host.querySelectorAll('[data-modal-cat]').forEach(b=>b.onclick=()=>{
        if(!window.TSBridge||!window.TSBridge.available())return;
        const k=b.dataset.modalCat;
        const cur=Array.isArray(raw.manualTags)?raw.manualTags.slice():manArr.slice();
        const i=cur.indexOf(k);
        if(i>=0)cur.splice(i,1);else cur.push(k);
        window.TSBridge.call('tags.setManual',{databaseId:state.databaseId,recordId:Number(raw.id),tagsCsv:cur.join(',')}).then(res=>{
          raw.manualTags=res.manualTags||cur;
          raw.tags=res.tags||[];
          draw();
          if(currentDetail&&Number(currentDetail.id)===Number(raw.id))renderDetail(currentDetail);
          toast('已更新分类标签',{type:'success'});
          search(false);
        }).catch(e=>toast(e.message||'更新失败',{type:'error'}));
      });
    };
    draw();
    if($('cat-tags-modal'))$('cat-tags-modal').classList.remove('hidden');
  }
  if($('cat-tags-close'))$('cat-tags-close').onclick=()=>$('cat-tags-modal').classList.add('hidden');
  if($('cat-tags-modal'))$('cat-tags-modal').addEventListener('click',e=>{if(e.target===$('cat-tags-modal'))$('cat-tags-modal').classList.add('hidden');});
  document.querySelectorAll('[data-cust-tab]').forEach(btn=>btn.onclick=()=>{
    activeCustTab=btn.dataset.custTab||'home';
    document.querySelectorAll('[data-cust-tab]').forEach(b=>{const act=b===btn;b.classList.toggle('active',act);b.setAttribute('aria-selected',String(act));});
    ['home','detailActions','detailSlots','taskTags'].forEach(k=>{const p=$('cust-pane-'+k);if(p)p.classList.toggle('hidden',k!==activeCustTab);});
  });
  function syncCustToggleBtn(id,on,onText,offText){
    const b=$(id);if(!b)return;
    b.classList.toggle('active',!!on);
    b.setAttribute('aria-pressed',String(!!on));
    b.textContent=on?onText:offText;
  }
  if($('cust-home-wrap-toggle'))$('cust-home-wrap-toggle').onclick=()=>{const p=getUiPrefs();p.homeWrap=!p.homeWrap;saveUiPrefs(p);renderDetailAndTaskPrefs();renderRows();};
  if($('cust-home-bool-toggle'))$('cust-home-bool-toggle').onclick=()=>{const p=getUiPrefs();p.homeBoolShort=!p.homeBoolShort;saveUiPrefs(p);renderDetailAndTaskPrefs();renderRows();};
  if($('cust-detail-compact-tags'))$('cust-detail-compact-tags').onclick=()=>{const p=getUiPrefs();p.detailCompactTags=!p.detailCompactTags;saveUiPrefs(p);renderDetailAndTaskPrefs();if(currentDetail&&!$('detail').classList.contains('hidden'))renderDetail(currentDetail);};
  if($('cust-reset-layout-btn'))$('cust-reset-layout-btn').onclick=()=>{const p=defaultUiPrefs();p.homeDbCols=getUiPrefs().homeDbCols;saveUiPrefs(p);renderDetailAndTaskPrefs();if(currentDetail&&!$('detail').classList.contains('hidden'))renderDetail(currentDetail);toast('已恢复默认详情页布局');};
  function renderDetailAndTaskPrefs(){
    const p=getUiPrefs();
    syncCustToggleBtn('cust-home-wrap-toggle',p.homeWrap,'自动折行','单行滑动');
    syncCustToggleBtn('cust-home-bool-toggle',p.homeBoolShort,'智能简写','原样显示');
    syncCustToggleBtn('cust-detail-compact-tags',p.detailCompactTags,'精简模式','全部展开');
    // Tab 1: Home builtin chips
    const hbHost=$('cust-home-builtin');
    if(hbHost){
      hbHost.innerHTML=HOME_BADGE_REGISTRY.map(b=>{
        const on=p.homeBuiltins[b.id]!==false;
        return '<div class="ts-cust-row"><span>'+esc(b.label)+'</span><div class="ts-cust-row-ctrls"><button type="button" class="ts-mini-btn'+(on?' active':'')+'" data-hb-toggle="'+b.id+'">'+(on?'显示':'隐藏')+'</button></div></div>';
      }).join('');
      hbHost.querySelectorAll('[data-hb-toggle]').forEach(btn=>btn.onclick=()=>{
        const next=getUiPrefs(),k=btn.dataset.hbToggle;
        next.homeBuiltins[k]=!(next.homeBuiltins[k]!==false);
        saveUiPrefs(next);renderDetailAndTaskPrefs();renderRows();
      });
    }
    // Tab 1: Dynamic DB columns
    const colHost=$('cust-home-dbcols');
    if(colHost){
      const allCols=(state.fields||[]).map(f=>f.label).filter(l=>l&&!EXCLUDE_CARD_COLS.has(l)&&!/^未命名列/.test(l));
      const uniqueCols=Array.from(new Set(allCols));
      const selected=p.homeDbCols.filter(c=>uniqueCols.includes(c));
      const unselected=uniqueCols.filter(c=>!selected.includes(c));
      const ordered=selected.concat(unselected);
      if(!ordered.length){
        colHost.innerHTML='<span class="box-loc-note">导入数据库后自动列出全部可用表头列</span>';
      }else{
        colHost.innerHTML=ordered.map(col=>{
          const idx=selected.indexOf(col),on=idx>=0;
          return '<div class="ts-cust-row"><span>'+esc(col)+'</span><div class="ts-cust-row-ctrls">'
            +(on?'<button type="button" class="ts-mini-btn" data-col-up="'+idx+'"'+(idx===0?' disabled':'')+'>↑</button><button type="button" class="ts-mini-btn" data-col-dn="'+idx+'"'+(idx===selected.length-1?' disabled':'')+'>↓</button>':'')
            +'<button type="button" class="ts-mini-btn'+(on?' active':'')+'" data-col-toggle="'+esc(col)+'">'+(on?'已选':'添加')+'</button></div></div>';
        }).join('');
        colHost.querySelectorAll('[data-col-toggle]').forEach(btn=>btn.onclick=()=>{
          const next=getUiPrefs(),col=btn.dataset.colToggle;
          const pos=next.homeDbCols.indexOf(col);
          if(pos>=0)next.homeDbCols.splice(pos,1);else next.homeDbCols.push(col);
          saveUiPrefs(next);renderDetailAndTaskPrefs();
          search(false);
        });
        colHost.querySelectorAll('[data-col-up]').forEach(btn=>btn.onclick=()=>{
          const next=getUiPrefs(),i=Number(btn.dataset.colUp);
          if(i>0){const t=next.homeDbCols[i-1];next.homeDbCols[i-1]=next.homeDbCols[i];next.homeDbCols[i]=t;saveUiPrefs(next);renderDetailAndTaskPrefs();renderRows();}
        });
        colHost.querySelectorAll('[data-col-dn]').forEach(btn=>btn.onclick=()=>{
          const next=getUiPrefs(),i=Number(btn.dataset.colDn);
          if(i<next.homeDbCols.length-1){const t=next.homeDbCols[i+1];next.homeDbCols[i+1]=next.homeDbCols[i];next.homeDbCols[i]=t;saveUiPrefs(next);renderDetailAndTaskPrefs();renderRows();}
        });
      }
    }
    // Tab 2: Detail actions 3-state (outer / menu / hidden) + reorder
    const actHost=$('cust-detail-actions-list');
    if(actHost){
      actHost.innerHTML=p.detailActionOrder.map((id,idx)=>{
        const def=DETAIL_ACTION_REGISTRY.find(a=>a.id===id);if(!def)return '';
        const st=p.detailActionState[id]||def.defState;
        return '<div class="ts-cust-row"><span>'+esc(def.label)+'</span><div class="ts-cust-row-ctrls">'
          +'<div class="ts-state-seg">'
          +'<button type="button" class="'+(st==='outer'?'active':'')+'" data-act-id="'+id+'" data-act-st="outer">外排</button>'
          +'<button type="button" class="'+(st==='menu'?'active':'')+'" data-act-id="'+id+'" data-act-st="menu">⋯内</button>'
          +'<button type="button" class="'+(st==='hidden'?'active':'')+'" data-act-id="'+id+'" data-act-st="hidden">隐藏</button>'
          +'</div>'
          +'<button type="button" class="ts-mini-btn" data-act-up="'+idx+'"'+(idx===0?' disabled':'')+'>↑</button>'
          +'<button type="button" class="ts-mini-btn" data-act-dn="'+idx+'"'+(idx===p.detailActionOrder.length-1?' disabled':'')+'>↓</button>'
          +'</div></div>';
      }).join('');
      actHost.querySelectorAll('[data-act-id]').forEach(btn=>btn.onclick=()=>{
        const next=getUiPrefs();next.detailActionState[btn.dataset.actId]=btn.dataset.actSt;
        saveUiPrefs(next);renderDetailAndTaskPrefs();
        if(currentDetail&&!$('detail').classList.contains('hidden'))renderDetail(currentDetail);
      });
      actHost.querySelectorAll('[data-act-up]').forEach(btn=>btn.onclick=()=>{
        const next=getUiPrefs(),i=Number(btn.dataset.actUp);
        if(i>0){const t=next.detailActionOrder[i-1];next.detailActionOrder[i-1]=next.detailActionOrder[i];next.detailActionOrder[i]=t;saveUiPrefs(next);renderDetailAndTaskPrefs();if(currentDetail&&!$('detail').classList.contains('hidden'))renderDetail(currentDetail);}
      });
      actHost.querySelectorAll('[data-act-dn]').forEach(btn=>btn.onclick=()=>{
        const next=getUiPrefs(),i=Number(btn.dataset.actDn);
        if(i<next.detailActionOrder.length-1){const t=next.detailActionOrder[i+1];next.detailActionOrder[i+1]=next.detailActionOrder[i];next.detailActionOrder[i]=t;saveUiPrefs(next);renderDetailAndTaskPrefs();if(currentDetail&&!$('detail').classList.contains('hidden'))renderDetail(currentDetail);}
      });
    }
    // Tab 3: Detail slots visibility + reorder
    const slotHost=$('cust-detail-slots-list');
    if(slotHost){
      slotHost.innerHTML=p.detailSlotOrder.map((id,idx)=>{
        const def=DETAIL_SLOT_REGISTRY.find(s=>s.id===id);if(!def)return '';
        const on=def.locked||(p.detailSlotVisible[id]!==false);
        return '<div class="ts-cust-row"><span>'+esc(def.label)+(def.locked?' <small style="opacity:.55">(必显)</small>':'')+'</span><div class="ts-cust-row-ctrls">'
          +'<button type="button" class="ts-mini-btn'+(on?' active':'')+'" data-slot-toggle="'+id+'"'+(def.locked?' disabled':'')+'>'+(on?'显示':'隐藏')+'</button>'
          +'<button type="button" class="ts-mini-btn" data-slot-up="'+idx+'"'+(idx===0?' disabled':'')+'>↑</button>'
          +'<button type="button" class="ts-mini-btn" data-slot-dn="'+idx+'"'+(idx===p.detailSlotOrder.length-1?' disabled':'')+'>↓</button>'
          +'</div></div>';
      }).join('');
      slotHost.querySelectorAll('[data-slot-toggle]').forEach(btn=>btn.onclick=()=>{
        const next=getUiPrefs(),id=btn.dataset.slotToggle;
        next.detailSlotVisible[id]=!(next.detailSlotVisible[id]!==false);
        saveUiPrefs(next);renderDetailAndTaskPrefs();
        if(currentDetail&&!$('detail').classList.contains('hidden'))renderDetail(currentDetail);
      });
      slotHost.querySelectorAll('[data-slot-up]').forEach(btn=>btn.onclick=()=>{
        const next=getUiPrefs(),i=Number(btn.dataset.slotUp);
        if(i>0){const t=next.detailSlotOrder[i-1];next.detailSlotOrder[i-1]=next.detailSlotOrder[i];next.detailSlotOrder[i]=t;saveUiPrefs(next);renderDetailAndTaskPrefs();if(currentDetail&&!$('detail').classList.contains('hidden'))renderDetail(currentDetail);}
      });
      slotHost.querySelectorAll('[data-slot-dn]').forEach(btn=>btn.onclick=()=>{
        const next=getUiPrefs(),i=Number(btn.dataset.slotDn);
        if(i<next.detailSlotOrder.length-1){const t=next.detailSlotOrder[i+1];next.detailSlotOrder[i+1]=next.detailSlotOrder[i];next.detailSlotOrder[i]=t;saveUiPrefs(next);renderDetailAndTaskPrefs();if(currentDetail&&!$('detail').classList.contains('hidden'))renderDetail(currentDetail);}
      });
    }
    // Tab 4: Task tags
    const taskHost=$('custom-task-tags-list');
    if(taskHost){
      const list=getCustomTaskTags();
      const ed=!!settingsTagsEditing.task;
      taskHost.className='ts-jchip-group'+(ed?' editing':'');
      taskHost.innerHTML=list.length
        ?(list.map((t,idx)=>'<span class="ts-jchip" data-jchip-idx="'+idx+'" role="button" tabindex="0">'+esc(t)
          +'<button type="button" class="ts-jchip-x" data-jchip-del="'+idx+'" aria-label="删除任务标签 '+esc(t)+'">×</button></span>').join('')
          +(ed?'<button type="button" id="done-settings-task-tags" class="ts-jchip-done">✓ 完成</button>':''))
        :'<span class="box-loc-note">当前暂无任务标签</span>';
      if(list.length){
        bindJiggleChipGroup(taskHost,{
          editing:ed,
          onEnterEdit:()=>{settingsTagsEditing.task=true;renderDetailAndTaskPrefs();},
          onToggle:()=>{toast('长按标签进入摇晃编辑后可点右上角 × 删除');},
          onDelete:idx=>{
            const cur=getCustomTaskTags();
            const rm=cur[idx];
            cur.splice(idx,1);
            state.customTaskTags=cur;
            save();
            renderDetailAndTaskPrefs();
            toast('已删除任务标签：'+(rm||''));
          }
        });
        if($('done-settings-task-tags'))$('done-settings-task-tags').onclick=()=>{settingsTagsEditing.task=false;renderDetailAndTaskPrefs();};
      }
    }
  }
  const addTaskTagBtn=$('add-task-tag-btn'),addTaskTagInp=$('add-task-tag-input');
  if(addTaskTagBtn&&addTaskTagInp){
    const doAddTaskTag=()=>{
      const val=String(addTaskTagInp.value||'').trim().slice(0,16);
      if(!val){toast('请输入任务标签');return;}
      const cur=getCustomTaskTags();
      if(cur.includes(val)){toast('该任务标签已存在');addTaskTagInp.value='';return;}
      cur.push(val);
      state.customTaskTags=cur;
      addTaskTagInp.value='';
      save();
      renderDetailAndTaskPrefs();
      toast('已添加任务标签：'+val);
    };
    addTaskTagBtn.onclick=doAddTaskTag;
    addTaskTagInp.addEventListener('keydown',e=>{if(e.key==='Enter'){e.preventDefault();doAddTaskTag();}});
  }
  /* Unified Seesaw-Jiggle Long-Press Editable Chip Engine (App-wide Standard) */
  function bindJiggleChipGroup(container,opts){
    if(!container)return;
    const editing=!!(opts&&opts.editing);
    let pressTimer=null,startPt=null,suppressClick=false;
    const clearPress=()=>{if(pressTimer){clearTimeout(pressTimer);pressTimer=null;}};
    container.querySelectorAll('.ts-jchip').forEach(chip=>{
      const idx=Number(chip.dataset.jchipIdx);
      chip.addEventListener('pointerdown',e=>{
        if(e.target&&e.target.closest('.ts-jchip-x'))return;
        if(e.pointerType==='mouse'&&e.button!==0)return;
        clearPress();
        startPt={x:e.clientX,y:e.clientY};
        suppressClick=false;
        if(!editing){
          pressTimer=setTimeout(()=>{
            pressTimer=null;
            suppressClick=true;
            try{if(navigator.vibrate)navigator.vibrate(25);}catch(_){}
            if(opts&&opts.onEnterEdit)opts.onEnterEdit();
          },420);
        }
      });
      chip.addEventListener('pointermove',e=>{
        if(startPt&&(Math.abs(e.clientX-startPt.x)>8||Math.abs(e.clientY-startPt.y)>8))clearPress();
      });
      chip.addEventListener('pointerup',clearPress);
      chip.addEventListener('pointercancel',clearPress);
      chip.addEventListener('pointerleave',clearPress);
      chip.addEventListener('contextmenu',e=>{
        e.preventDefault();
        clearPress();
        if(!editing&&opts&&opts.onEnterEdit){
          suppressClick=true;
          opts.onEnterEdit();
        }
      });
      chip.addEventListener('click',e=>{
        if(e.target&&e.target.closest('.ts-jchip-x'))return;
        if(suppressClick){suppressClick=false;e.preventDefault();return;}
        if(editing)return;
        if(opts&&opts.onToggle)opts.onToggle(idx);
      });
    });
    container.querySelectorAll('.ts-jchip-x').forEach(xbtn=>{
      xbtn.addEventListener('click',e=>{
        e.stopPropagation();
        e.preventDefault();
        const idx=Number(xbtn.dataset.jchipDel);
        if(opts&&opts.onDelete)opts.onDelete(idx);
      });
    });
  }
  let taskTagsEditing=false;
  function renderTaskAddChips(){
    const host=$('task-add-chips');if(!host)return;
    const base=getCustomTaskTags();
    const all=base.slice();
    taskAddSelected.forEach(t=>{if(!all.includes(t))all.push(t);});
    host.className='ts-jchip-group'+(taskTagsEditing?' editing':'');
    host.innerHTML=all.map((t,idx)=>'<span class="ts-jchip'+(taskAddSelected.has(t)?' active':'')+'" data-jchip-idx="'+idx+'" role="button" tabindex="0">'+esc(t)
      +'<button type="button" class="ts-jchip-x" data-jchip-del="'+idx+'" aria-label="删除 '+esc(t)+'">×</button></span>').join('')
      +(taskTagsEditing?'<button type="button" id="task-chip-done" class="ts-jchip-done">✓ 完成</button>'
        :'<button type="button" id="task-chip-add" class="ts-jchip-add">+ 新增</button>');
    bindJiggleChipGroup(host,{
      editing:taskTagsEditing,
      onEnterEdit:()=>{taskTagsEditing=true;renderTaskAddChips();},
      onToggle:idx=>{
        const t=all[idx];if(!t)return;
        if(taskAddSelected.has(t))taskAddSelected.delete(t);else taskAddSelected.add(t);
        renderTaskAddChips();
      },
      onDelete:idx=>{
        const t=all[idx];if(!t)return;
        taskAddSelected.delete(t);
        const cur=getCustomTaskTags().filter(x=>x!==t);
        state.customTaskTags=cur;
        save();
        renderDetailAndTaskPrefs();
        renderTaskAddChips();
        toast('已删除标签：'+t);
      }
    });
    if($('task-chip-done'))$('task-chip-done').onclick=()=>{taskTagsEditing=false;renderTaskAddChips();};
    if($('task-chip-add'))$('task-chip-add').onclick=()=>openInputModal({title:'新增任务标签',desc:'输入快捷任务标签名称（如：查窃电、换表箱）',placeholder:'标签名称',value:''},val=>{
      const v=String(val||'').trim().slice(0,16);if(!v)return;
      const cur=getCustomTaskTags();
      if(!cur.includes(v)){cur.push(v);state.customTaskTags=cur;save();renderDetailAndTaskPrefs();}
      taskAddSelected.add(v);
      renderTaskAddChips();
      toast('已新增标签：'+v,{type:'success'});
    });
  }
  function openTaskAddModal(raw){
    if(!raw||!state.databaseId)return;
    taskAddRecord=raw;
    const prev=String(raw.taskTags||'').split(',').map(x=>x.trim()).filter(Boolean);
    taskAddSelected=new Set(prev);
    const nm=normalize(raw).name||'该户';
    if($('task-add-title'))$('task-add-title').textContent=raw.inTask?('编辑任务 · '+nm):('加入今日任务 · '+nm);
    if($('task-add-note'))$('task-add-note').value=String(raw.taskNote||'');
    if($('task-add-remove'))$('task-add-remove').classList.toggle('hidden',!raw.inTask);
    renderTaskAddChips();
    if($('task-add-modal'))$('task-add-modal').classList.remove('hidden');
  }
  if($('task-add-cancel'))$('task-add-cancel').onclick=()=>$('task-add-modal').classList.add('hidden');
  if($('task-add-modal'))$('task-add-modal').addEventListener('click',e=>{if(e.target===$('task-add-modal'))$('task-add-modal').classList.add('hidden');});
  if($('task-add-remove'))$('task-add-remove').onclick=()=>{
    if(!taskAddRecord||!window.TSBridge||!window.TSBridge.available())return;
    const target=taskAddRecord;
    window.TSBridge.call('task.remove',{databaseId:state.databaseId,recordId:Number(target.id)}).then(res=>{
      target.inTask=false;target.taskTags='';target.taskNote='';
      const rowHit=(currentRows||[]).find(x=>Number(x.id)===Number(target.id));
      if(rowHit){rowHit.inTask=false;rowHit.taskTags='';rowHit.taskNote='';}
      $('task-add-modal').classList.add('hidden');
      updateTaskBadge(Number(res.totalTasks||0));
      if(currentDetail&&Number(currentDetail.id)===Number(target.id)){currentDetail.inTask=false;currentDetail.taskTags='';currentDetail.taskNote='';renderDetail(currentDetail);}
      renderRows();
      toast('已从今日任务移出');
    }).catch(e=>toast(e.message||'移出失败',{type:'error'}));
  };
  if($('task-add-form'))$('task-add-form').onsubmit=e=>{
    e.preventDefault();
    if(!taskAddRecord||!window.TSBridge||!window.TSBridge.available())return;
    const target=taskAddRecord;
    const tagsCsv=Array.from(taskAddSelected).join(',');
    const note=String(($('task-add-note')&&$('task-add-note').value)||'').trim();
    window.TSBridge.call('task.save',{databaseId:state.databaseId,recordId:Number(target.id),tagsCsv,note}).then(res=>{
      target.inTask=true;target.taskTags=tagsCsv;target.taskNote=note;
      const rowHit=(currentRows||[]).find(x=>Number(x.id)===Number(target.id));
      if(rowHit){rowHit.inTask=true;rowHit.taskTags=tagsCsv;rowHit.taskNote=note;}
      $('task-add-modal').classList.add('hidden');
      updateTaskBadge(Number(res.totalTasks||0));
      if(currentDetail&&Number(currentDetail.id)===Number(target.id)){currentDetail.inTask=true;currentDetail.taskTags=tagsCsv;currentDetail.taskNote=note;renderDetail(currentDetail);}
      renderRows();
      toast('已保存今日任务'+(tagsCsv?'（'+tagsCsv+'）':''),{type:'success'});
    }).catch(e=>toast(e.message||'保存任务失败',{type:'error'}));
  };
  if($('detail'))$('detail').addEventListener('click',e=>{
    const mm=$('detail-more-menu'),mb=$('detail-more-btn');
    if(!mm||mm.classList.contains('hidden'))return;
    if(e.target===mb||(mb&&mb.contains(e.target))||mm.contains(e.target))return;
    mm.classList.add('hidden');
    if(mb)mb.setAttribute('aria-expanded','false');
  });
  function updateTaskBadge(todoCount){const b=$('tasks-badge');if(!b)return;b.textContent=String(todoCount);b.classList.toggle('hidden',!(todoCount>0));}
  function renderTasksModal(){
    if(!tasksData)return;
    const totalT=Number(tasksData.total||0),doneT=Number(tasksData.doneCount||0);
    const pct=totalT>0?Math.round(doneT*100/totalT):0;
    if($('task-progress-fill'))$('task-progress-fill').style.width=pct+'%';
    if($('task-progress-text'))$('task-progress-text').textContent='已完成 '+doneT+' / '+totalT;
    document.querySelectorAll('[data-task-filter]').forEach(btn=>btn.classList.toggle('active',btn.dataset.taskFilter===taskFilter));
    const allItems=Array.isArray(tasksData.items)?tasksData.items:[];
    const tagHost=$('task-tag-filter-bar');
    if(tagHost){
      const found=new Set();
      allItems.forEach(it=>String(it.taskTags||'').split(',').map(s=>s.trim()).filter(Boolean).forEach(t=>found.add(t)));
      const tagList=Array.from(found);
      if(taskTagFilter&&!found.has(taskTagFilter))taskTagFilter='';
      tagHost.innerHTML=tagList.length
        ?('<button type="button" class="ts-cat-btn'+(!taskTagFilter?' active':'')+'" data-task-tag-flt="">全部标签</button>'
          +tagList.map(t=>'<button type="button" class="ts-cat-btn'+(taskTagFilter===t?' active':'')+'" data-task-tag-flt="'+esc(t)+'">'+esc(t)+'</button>').join(''))
        :'';
      tagHost.querySelectorAll('[data-task-tag-flt]').forEach(b=>b.onclick=()=>{
        taskTagFilter=b.dataset.taskTagFlt||'';
        renderTasksModal();
      });
    }
    const items=taskTagFilter?allItems.filter(it=>String(it.taskTags||'').split(',').map(s=>s.trim()).includes(taskTagFilter)):allItems;
    const list=$('task-list');if(!list)return;
    if(!items.length){list.innerHTML='<div class="migrate-empty">'+(totalT?'当前分类/标签下无记录':'还没有今日任务，可在用户详情右上角「⋯」点击“加入今日任务”或点下方批量粘贴导入')+'</div>';return}
    list.innerHTML=items.map((raw,i)=>{
      const st=String(raw.noteStatus||'');
      const tag=st==='ok'?'<span class="status-badge ok">已核实</span>':st==='issue'?'<span class="status-badge issue">待消缺</span>':'<span class="status-badge">待办</span>';
      const tChips=String(raw.taskTags||'').split(',').map(s=>s.trim()).filter(Boolean).map(t=>'<span class="ts-chip task">'+esc(t)+'</span>').join('');
      const tNote=String(raw.taskNote||'').trim();
      return '<button type="button" class="task-row" data-task-open="'+i+'"><div class="task-row-info"><strong>'+esc(raw.name||'未填户名')+' · '+esc(raw.account||'')+'</strong><small>'+esc(raw.area||'')+(raw.asset?' · 表尾 '+esc(String(raw.asset).slice(-5)):'')+'</small>'+(tChips||tNote?'<div class="ts-badge-row" style="margin-top:4px">'+tChips+(tNote?'<span class="task-row-note">'+esc(tNote)+'</span>':'')+'</div>':'')+'</div>'+tag+'</button>';
    }).join('');
    list.querySelectorAll('[data-task-open]').forEach(btn=>btn.onclick=()=>{const it=items[Number(btn.dataset.taskOpen)];if(it){$('tasks-modal').classList.add('hidden');openDetail(it,false);}});
  }
  function openTasksModal(){if(!ready||busy()||!state.databaseId)return;$('tasks-modal').classList.remove('hidden');latestTasks=send('listTasks',[taskFilter,state.databaseId]);}
  if($('onboarding-next'))$('onboarding-next').onclick=()=>{if(onboardingSlide<2){onboardingSlide++;updateOnboardingSlide();}else finishOnboarding();};
  if($('onboarding-skip'))$('onboarding-skip').onclick=finishOnboarding;
  if($('onboarding-privacy'))$('onboarding-privacy').onclick=()=>window.openPrivacyModal();
  if($('open-onboarding'))$('open-onboarding').onclick=openOnboarding;
  if($('open-privacy'))$('open-privacy').onclick=()=>window.openPrivacyModal();
  if($('privacy-close'))$('privacy-close').onclick=()=>$('privacy-modal').classList.add('hidden');
  if($('privacy-modal'))$('privacy-modal').addEventListener('click',e=>{if(e.target===$('privacy-modal'))$('privacy-modal').classList.add('hidden')});
  if($('remote-notice-close'))$('remote-notice-close').onclick=()=>{if($('remote-notice-banner'))$('remote-notice-banner').classList.add('hidden');if(activeNotice&&activeNotice.id)native('dismissRemoteNotice',[activeNotice.id]);};
  if($('remote-notice-link'))$('remote-notice-link').onclick=()=>{if(activeNotice&&activeNotice.url)native('openSafeUrl',[activeNotice.url]);};
  function formatMeters(m){if(m<0)return '已记录坐标';return m>=1000?(m/1000).toFixed(2)+' km':m+' m';}
  function renderNearbyModal(data){
    const list=$('nearby-list'),desc=$('nearby-desc');if(!list)return;
    const items=Array.isArray(data.items)?data.items:[];
    if(desc)desc.textContent=data.hasOrigin?'已获取当前定位，按由近到远排序（已自动 GCJ-02 纠偏）':'暂未获取到当前 GPS，按最近记录时间排序（开启定位可测距）';
    if(!items.length){list.innerHTML='<div class="migrate-empty">还没有记录过任何表箱 GPS 坐标。<br>打开任意带表箱的用户详情页，点击“记录表箱位置”即可加入附近雷达。</div>';return}
    list.innerHTML=items.map((b,i)=>{
      const isBox=(!b.kind||b.kind==='box');
      const titlePrefix=isBox?'表箱 ':'用户 ';
      const actBtn=isBox?(b.meterCount?'<button type="button" data-nb-box="'+i+'">宫格</button>':''):(Number(b.recordId||0)>0?'<button type="button" data-nb-detail="'+i+'">详情</button>':'');
      return '<div class="nearby-card"><div class="nearby-info"><strong>'+esc(formatMeters(Number(b.distanceMeters)))+' · '+titlePrefix+esc(b.boxAsset)+'</strong><small>'+(isBox?(b.meterCount?'共 '+b.meterCount+' 块表':'跨库表箱'):'单户定位')+(b.sampleArea?' · '+esc(b.sampleArea):'')+(b.label?' · '+esc(b.label):'')+'</small></div><div class="nearby-actions">'+actBtn+'<button type="button" data-nb-nav="'+i+'">导航</button></div></div>';
    }).join('');
    list.querySelectorAll('[data-nb-box]').forEach(btn=>btn.onclick=()=>{const b=items[Number(btn.dataset.nbBox)];if(b){$('nearby-modal').classList.add('hidden');viewBox(b.boxAsset,null);}});
    list.querySelectorAll('[data-nb-detail]').forEach(btn=>btn.onclick=()=>{const b=items[Number(btn.dataset.nbDetail)];if(b&&Number(b.recordId||0)>0){$('nearby-modal').classList.add('hidden');openDetail({id:Number(b.recordId),name:b.sampleName||''},false);}});
    list.querySelectorAll('[data-nb-nav]').forEach(btn=>btn.onclick=()=>{const b=items[Number(btn.dataset.nbNav)];if(b)native('navigateTo',[Number(b.lat),Number(b.lng),b.label||((!b.kind||b.kind==='box'?'表箱 ':'')+b.boxAsset),'']);});
  }
  function openNearbyModal(){if(!ready||busy())return;$('nearby-modal').classList.remove('hidden');$('nearby-list').innerHTML='<div class="migrate-empty">正在测算附近表箱距离…</div>';send('listNearbyBoxes',[state.databaseId]);}
  if($('open-nearby-btn'))$('open-nearby-btn').onclick=openNearbyModal;
  if($('open-nearby-data'))$('open-nearby-data').onclick=openNearbyModal;
  if($('backfill-landmarks-btn'))$('backfill-landmarks-btn').onclick=()=>{
    if(!nativeSettings.amapKeySet){toast('请先在【设置 → 地图与识图服务】配置高德 Key');return}
    toast('正在批量补全村名地标…');
    send('backfillBoxLandmarks',[]);
  };
  if($('nearby-refresh'))$('nearby-refresh').onclick=openNearbyModal;
  if($('nearby-close'))$('nearby-close').onclick=()=>$('nearby-modal').classList.add('hidden');
  let activeSmsRecord=null,activeSmsKey='visit';
  function buildSmsTemplate(tplKey,r){
    const name=r.name||'用户',acc=r.account||'—',tail=r.asset?Array.from(r.asset).slice(-5).join(''):'—';
    if(tplKey==='fault')return name+'您好，供电所工作人员联系您核查电表（户号'+acc+'，表尾'+tail+'）运行情况，方便时请联系确认现场开门时间，感谢配合！';
    if(tplKey==='power')return name+'您好，因附近线路检修/消缺，您名下电表（户号'+acc+'）可能短时停电，请提前做好准备，不便之处敬请谅解。';
    if(tplKey==='replace')return name+'您好，供电所计划为您更换智能电表（户号'+acc+'，原表尾'+tail+'），请留意表箱附近作业并配合确认，谢谢！';
    return name+'您好，供电所工作人员计划上门核查表计（户号'+acc+'，表尾'+tail+'），请问您今天方便吗？';
  }
  function openSmsTemplateModal(r){
    activeSmsRecord=r;activeSmsKey='visit';
    const m=$('sms-template-modal'),tx=$('sms-tpl-text');
    if(!m||!tx)return;
    document.querySelectorAll('[data-sms-tpl]').forEach(b=>b.classList.toggle('active',b.dataset.smsTpl==='visit'));
    tx.value=buildSmsTemplate('visit',r);
    m.classList.remove('hidden');
  }
  document.querySelectorAll('[data-sms-tpl]').forEach(btn=>btn.onclick=()=>{
    activeSmsKey=btn.dataset.smsTpl||'visit';
    document.querySelectorAll('[data-sms-tpl]').forEach(b=>b.classList.toggle('active',b===btn));
    if(activeSmsRecord&&$('sms-tpl-text'))$('sms-tpl-text').value=buildSmsTemplate(activeSmsKey,activeSmsRecord);
  });
  if($('sms-tpl-copy'))$('sms-tpl-copy').onclick=()=>{const t=$('sms-tpl-text')?$('sms-tpl-text').value:'';if(t)copy(t,'话术已复制，可直接粘贴到微信');};
  if($('sms-tpl-send'))$('sms-tpl-send').onclick=()=>{const t=$('sms-tpl-text')?$('sms-tpl-text').value:'';if(!activeSmsRecord||!activeSmsRecord.phone){toast('该户暂无有效手机号');return}native('openSms',[activeSmsRecord.phone,t]);};
  let tailPadValue='',latestTailPreview='',tailPreviewTimer=null;
  function updateTailPadDisplay(){
    const disp=$('tail-pad-display'),pv=$('tail-pad-preview');
    if(!disp||!pv)return;
    clearTimeout(tailPreviewTimer);
    if(!tailPadValue){disp.textContent='输入电表后 4–8 位';disp.classList.add('empty');pv.textContent='输入 4 位以上自动预览匹配户数';return;}
    disp.textContent=tailPadValue;disp.classList.remove('empty');
    if(tailPadValue.length<4){pv.textContent='请至少输入 4 位数字';return;}
    if(!state.databaseId){pv.textContent='请先导入数据库';return;}
    pv.textContent='正在检索尾号…';
    const q=tailPadValue;
    tailPreviewTimer=setTimeout(()=>{latestTailPreview=send('search',[q,'tail',5,0,state.databaseId],{tailPreview:true});},80);
  }
  function openTailKeypadModal(){
    if(!ready||busy())return;
    tailPadValue='';
    updateTailPadDisplay();
    $('tail-keypad-modal').classList.remove('hidden');
  }
  if($('open-tail-pad-btn'))$('open-tail-pad-btn').onclick=openTailKeypadModal;
  if($('voice-search-btn'))$('voice-search-btn').onclick=()=>native('startVoiceSearch',['tail']);
  if($('tail-pad-voice'))$('tail-pad-voice').onclick=()=>native('startVoiceSearch',['tail']);
  if($('tail-pad-close'))$('tail-pad-close').onclick=()=>$('tail-keypad-modal').classList.add('hidden');
  if($('tail-keypad-modal'))$('tail-keypad-modal').addEventListener('click',e=>{if(e.target===$('tail-keypad-modal'))$('tail-keypad-modal').classList.add('hidden')});
  document.querySelectorAll('[data-tail-key]').forEach(btn=>btn.onclick=()=>{
    const k=btn.dataset.tailKey||'';
    if(k==='clear')tailPadValue='';
    else if(k==='back')tailPadValue=tailPadValue.slice(0,-1);
    else if(tailPadValue.length<12)tailPadValue+=k;
    updateTailPadDisplay();
  });
  if($('tail-pad-submit'))$('tail-pad-submit').onclick=()=>{
    if(tailPadValue.length<4){toast('请至少输入 4 位数字');return;}
    const q=tailPadValue;
    $('tail-keypad-modal').classList.add('hidden');
    state.query=q;state.mode='tail';$('search-input').value=q;updateFilters();switchTab('query');search(false);remember(q,'tail',0);
  };
  if($('sms-tpl-close'))$('sms-tpl-close').onclick=()=>$('sms-template-modal').classList.add('hidden');
  if($('sms-template-modal'))$('sms-template-modal').addEventListener('click',e=>{if(e.target===$('sms-template-modal'))$('sms-template-modal').classList.add('hidden')});
  let historySubTab='recent',areaStatsTimer=null;
  document.querySelectorAll('[data-history-tab]').forEach(btn=>btn.onclick=()=>{
    historySubTab=btn.dataset.historyTab||'recent';
    document.querySelectorAll('[data-history-tab]').forEach(b=>{const act=b===btn;b.classList.toggle('active',act);b.setAttribute('aria-selected',String(act));});
    if($('clear-history'))$('clear-history').style.visibility=historySubTab==='recent'?'visible':'hidden';
    if(historySubTab==='favorites'){if(state.databaseId)send('listFavorites',[state.databaseId]);else renderFavorites([]);}
    else renderHistory();
  });
  function renderFavorites(rows){
    const list=$('history-list');if(!list)return;
    if(!rows.length){list.innerHTML='<div class="empty"><div class="empty-icon">'+icon('heart')+'</div><h3>暂无星标收藏</h3><p>在用户详情页右上角点 ☆ 收藏重点户，<br>常驻置顶随时秒开。</p></div>';return;}
    list.innerHTML=rows.map((raw,i)=>{const r=normalize(raw);return '<button class="history-card" data-fav-idx="'+i+'"><span class="history-icon">★</span><span class="history-text"><span class="history-query">'+esc(r.name)+' '+statusBadgeHtml(raw.noteStatus||'')+'</span><span class="history-desc">'+esc([r.account,r.area,r.asset].filter(Boolean).join(' · '))+'</span></span>'+icon('chevron')+'</button>';}).join('');
    list.querySelectorAll('[data-fav-idx]').forEach(el=>el.onclick=()=>openDetail(rows[Number(el.dataset.favIdx)],false));
  }
  function openAreaStatsModal(){if(!ready||busy()||!state.databaseId)return;$('area-stats-modal').classList.remove('hidden');if($('area-stats-search'))$('area-stats-search').value='';$('area-stats-list').innerHTML='<div class="migrate-empty">正在统计全部台区进度…</div>';send('listAreaStats',[state.databaseId,'']);}
  function renderAreaStats(d){
    const list=$('area-stats-list');if(!list)return;
    const items=Array.isArray(d&&d.items)?d.items:[];
    if($('area-stats-desc'))$('area-stats-desc').textContent='共 '+Number(d&&d.totalAreas||items.length)+' 个台区 · 点击任意台区直接筛选';
    if(!items.length){list.innerHTML='<div class="migrate-empty">未找到匹配台区</div>';return;}
    list.innerHTML=items.map((a,i)=>{
      const tot=Math.max(1,Number(a.totalCount||0)),okPct=Math.round(Number(a.okCount||0)*100/tot),issPct=Math.round(Number(a.issueCount||0)*100/tot);
      return '<div class="area-stat-row" data-as-idx="'+i+'" style="cursor:pointer"><div class="area-stat-head"><span>'+esc(a.area)+'</span><span style="display:flex;align-items:center;gap:8px"><span>'+tot+' 户</span><button type="button" class="setting-action-btn" data-mc-area="'+i+'" style="padding:3px 9px;font-size:12px;min-height:26px">核表</button></span></div><div class="area-stat-meta">表箱 '+Number(a.locatedBoxCount||0)+'/'+Number(a.boxCount||0)+' 已定位 · 已核实 '+Number(a.okCount||0)+' · 异常 '+Number(a.issueCount||0)+'</div><div class="area-stat-bar"><span class="seg-ok" style="width:'+okPct+'%"></span><span class="seg-issue" style="width:'+issPct+'%"></span></div></div>';
    }).join('');
    list.querySelectorAll('[data-mc-area]').forEach(btn=>btn.onclick=e=>{
      e.stopPropagation();
      const a=items[Number(btn.dataset.mcArea)];if(!a)return;
      $('area-stats-modal').classList.add('hidden');
      native('openMeterCheck',[a.area,state.databaseId||'']);
    });
    list.querySelectorAll('[data-as-idx]').forEach(btn=>btn.onclick=()=>{
      const a=items[Number(btn.dataset.asIdx)];if(!a)return;
      $('area-stats-modal').classList.add('hidden');
      let colIdx=fieldIndexByLabel('台区');if(colIdx<0)colIdx=fieldIndexByLabel('标准台区名称');
      if(colIdx>=0)jumpWithQuickFilter({conditions:[{i:colIdx,op:'equals',v:a.area}]});
      else{clearResultContext();boxHighlightId=null;resetAdvancedState();state.query=a.area;state.mode='all';$('search-input').value=a.area;updateFilters();switchTab('query');search(false);}
    });
  }
  if($('area-stats-close'))$('area-stats-close').onclick=()=>$('area-stats-modal').classList.add('hidden');
  if($('area-stats-modal'))$('area-stats-modal').addEventListener('click',e=>{if(e.target===$('area-stats-modal'))$('area-stats-modal').classList.add('hidden')});
  if($('area-stats-search'))$('area-stats-search').oninput=e=>{clearTimeout(areaStatsTimer);const q=e.target.value||'';areaStatsTimer=setTimeout(()=>{if(state.databaseId)send('listAreaStats',[state.databaseId,q]);},180);};
  if($('import-merge-btn'))$('import-merge-btn').onclick=()=>{if(!ready||busy()||!state.databaseId){toast('请先选择或导入一个数据库');return}native('importMergeCsv',[state.databaseId]);};
  if($('open-snapshots-btn'))$('open-snapshots-btn').onclick=()=>{if(!ready||busy())return;$('snapshots-modal').classList.remove('hidden');$('snapshots-list').innerHTML='<div class="migrate-empty">正在读取本地快照…</div>';send('listSnapshots',[]);};
  if($('snapshots-close'))$('snapshots-close').onclick=()=>$('snapshots-modal').classList.add('hidden');
  if($('snapshots-modal'))$('snapshots-modal').addEventListener('click',e=>{if(e.target===$('snapshots-modal'))$('snapshots-modal').classList.add('hidden')});
  if($('snapshot-create-now'))$('snapshot-create-now').onclick=()=>{if(state.databaseId)send('createManualSnapshot',[state.databaseId]);};
  function renderSnapshots(rows){
    const list=$('snapshots-list');if(!list)return;
    const arr=Array.isArray(rows)?rows:[];
    if(!arr.length){list.innerHTML='<div class="migrate-empty">暂无本地快照（增量合并前会自动创建，也可点下方手动创建）</div>';return;}
    list.innerHTML=arr.map((s,i)=>{
      const dt=new Date(Number(s.createdAt||0)),tm=dt.getFullYear()+'-'+String(dt.getMonth()+1).padStart(2,'0')+'-'+String(dt.getDate()).padStart(2,'0')+' '+String(dt.getHours()).padStart(2,'0')+':'+String(dt.getMinutes()).padStart(2,'0');
      const kb=Math.max(1,Math.round(Number(s.sizeBytes||0)/1024));
      return '<div class="snap-row"><div class="snap-row-info"><strong>'+esc(s.datasetName||'未命名')+' · '+Number(s.recordCount||0)+' 条</strong><small>'+esc(s.reason||'快照')+' · '+tm+' · '+kb+' KB</small></div><button type="button" class="setting-action-btn" data-snap-restore="'+esc(s.snapshotId)+'">回滚</button></div>';
    }).join('');
    list.querySelectorAll('[data-snap-restore]').forEach(btn=>btn.onclick=()=>{
      const sid=btn.dataset.snapRestore;
      openConfirmDialog('从快照回滚数据？','将用该快照完整恢复对应数据库的记录、备注、收藏和任务清单。','确认回滚',()=>send('restoreSnapshot',[sid]));
    });
  }
  document.querySelectorAll('[data-photo-tag]').forEach(btn=>btn.onclick=()=>{
    if(!activePhoto||!state.databaseId)return;
    const tag=btn.dataset.photoTag||'';
    document.querySelectorAll('[data-photo-tag]').forEach(b=>b.classList.toggle('active',b===btn));
    send('updateEvidencePhotoCaption',[Number(activePhoto.id),tag,state.databaseId]);
  });
  if($('nearby-modal'))$('nearby-modal').addEventListener('click',e=>{if(e.target===$('nearby-modal'))$('nearby-modal').classList.add('hidden')});
  if($('open-tasks-btn'))$('open-tasks-btn').onclick=openTasksModal;
  if($('open-tasks-data'))$('open-tasks-data').onclick=openTasksModal;
  if($('tasks-close'))$('tasks-close').onclick=()=>$('tasks-modal').classList.add('hidden');
  if($('tasks-modal'))$('tasks-modal').addEventListener('click',e=>{if(e.target===$('tasks-modal'))$('tasks-modal').classList.add('hidden')});
  document.querySelectorAll('[data-task-filter]').forEach(btn=>btn.onclick=()=>{taskFilter=btn.dataset.taskFilter||'all';if(state.databaseId)latestTasks=send('listTasks',[taskFilter,state.databaseId]);});
  if($('task-import-btn'))$('task-import-btn').onclick=()=>{if($('task-import-textarea'))$('task-import-textarea').value='';$('task-import-modal').classList.remove('hidden');setTimeout(()=>{if($('task-import-textarea'))$('task-import-textarea').focus()},40);};
  if($('task-import-cancel'))$('task-import-cancel').onclick=()=>$('task-import-modal').classList.add('hidden');
  if($('task-import-modal'))$('task-import-modal').addEventListener('click',e=>{if(e.target===$('task-import-modal'))$('task-import-modal').classList.add('hidden')});
  if($('task-import-form'))$('task-import-form').onsubmit=e=>{e.preventDefault();const val=String($('task-import-textarea').value||'').trim();if(!val){toast('请先粘贴包含户号或电表号的文字');return}$('task-import-modal').classList.add('hidden');if(state.databaseId)send('importTaskList',[val,state.databaseId]);};
  if($('task-export-zip-btn'))$('task-export-zip-btn').onclick=()=>{if(!ready||busy()||!state.databaseId)return;native('exportTaskReportZip',[state.databaseId]);};
  if($('task-clear-done-btn'))$('task-clear-done-btn').onclick=()=>{if(state.databaseId)send('clearTasks',[true,state.databaseId]);};
  if($('task-clear-all-btn'))$('task-clear-all-btn').onclick=()=>openConfirmDialog('清空今日任务？','清空后需重新添加任务（不会删除台账或备注）。','清空',()=>{if(state.databaseId)send('clearTasks',[false,state.databaseId]);});
  if($('photo-close'))$('photo-close').onclick=()=>$('photo-overlay').classList.add('hidden');
  if($('photo-share-btn'))$('photo-share-btn').onclick=()=>{if(activePhoto)native('shareEvidencePhoto',[activePhoto.fileName]);};
  if($('photo-delete-btn'))$('photo-delete-btn').onclick=()=>{if(activePhoto&&state.databaseId){send('deleteEvidencePhoto',[Number(activePhoto.id),state.databaseId]);$('photo-overlay').classList.add('hidden');}};
  if($('setting-app-lock'))$('setting-app-lock').onclick=()=>{
    if(appLockState.enabled){
      openInputModal({title:'关闭应用锁',desc:'请输入当前 4-6 位数字密码以关闭应用锁',placeholder:'输入密码'},pin=>send('disableAppLock',[pin]));
    }else{
      openInputModal({title:'设置应用锁密码',desc:'输入 4-6 位数字密码以保护本机台账与电话隐私',placeholder:'例如：1234'},pin=>send('enableAppLock',[pin,true]));
    }
  };
  if($('setting-lock-bio'))$('setting-lock-bio').onclick=()=>send('setAppLockBiometric',[!appLockState.biometric]);
  const RT_CAT_LABELS={GPS:'定位',SCAN:'扫码',SYNC:'同步',ERR:'异常',SYS:'系统'};
  function renderRuntimeLogsModal(payload){
    const meta=$('rt-logs-meta'),list=$('rt-logs-list');
    const entries=Array.isArray(payload&&payload.entries)?payload.entries:[];
    const totalN=Number(payload&&payload.totalCount||0);
    const kb=Math.max(0,Math.round(Number(payload&&payload.fileBytes||0)/1024));
    if(meta)meta.textContent='近期记录 '+totalN+' 条（本地 '+kb+' KB）· 源头脱敏，不含台账隐私与精确经纬度';
    if(!list)return;
    if(!entries.length){
      list.innerHTML='<div class="migrate-empty">该分类下暂无运行日志记录</div>';
      return;
    }
    list.innerHTML=entries.map(e=>{
      const lvl=e.lvl==='E'?'E':(e.lvl==='W'?'W':'I');
      const catLbl=RT_CAT_LABELS[e.cat]||e.cat||'系统';
      const ts=(e.date?String(e.date).slice(5)+' ':'')+String(e.time||'').slice(0,8);
      return '<div class="rt-log-row lvl-'+lvl+'">'
        +'<div class="rt-log-head"><span class="rt-log-cat">'+esc(catLbl)+(lvl==='E'?'·错':(lvl==='W'?'·警':''))+'</span><span class="rt-log-time">'+esc(ts)+'</span></div>'
        +'<div class="rt-log-msg">'+esc(e.msg||'')+'</div></div>';
    }).join('');
  }
  function loadRuntimeLogs(){
    document.querySelectorAll('[data-rt-cat]').forEach(b=>b.classList.toggle('active',b.dataset.rtCat===activeRuntimeLogCat));
    if($('rt-logs-list'))$('rt-logs-list').innerHTML='<div class="migrate-empty">正在读取本地运行日志…</div>';
    send('getRuntimeLogs',[activeRuntimeLogCat,160]);
  }
  function openRuntimeLogsModal(){
    activeRuntimeLogCat='ALL';
    if($('runtime-logs-modal'))$('runtime-logs-modal').classList.remove('hidden');
    loadRuntimeLogs();
  }
  if($('share-feedback'))$('share-feedback').onclick=()=>native('shareFeedback');
  if($('view-runtime-logs'))$('view-runtime-logs').onclick=openRuntimeLogsModal;
  if($('copy-feedback-summary'))$('copy-feedback-summary').onclick=()=>send('copyDiagnosticSummary',[]);
  if($('clear-crash-logs'))$('clear-crash-logs').onclick=()=>send('clearCrashLogs',[]);
  document.querySelectorAll('[data-rt-cat]').forEach(btn=>btn.onclick=()=>{activeRuntimeLogCat=btn.dataset.rtCat||'ALL';loadRuntimeLogs();});
  if($('rt-logs-refresh'))$('rt-logs-refresh').onclick=loadRuntimeLogs;
  if($('rt-logs-share'))$('rt-logs-share').onclick=()=>native('shareFeedback');
  if($('rt-logs-close'))$('rt-logs-close').onclick=()=>$('runtime-logs-modal').classList.add('hidden');
  if($('runtime-logs-modal'))$('runtime-logs-modal').addEventListener('click',e=>{if(e.target===$('runtime-logs-modal'))$('runtime-logs-modal').classList.add('hidden');});
  $('setting-clear-cache').onclick=()=>send('clearImportCache',[]);
  $('setting-reset-defaults').onclick=()=>openConfirmDialog('恢复默认设置？','仅重置字体大小、深色模式、扫码提示音与外勤偏好。<br>本地数据库、历史查询与备注完整保留。','恢复默认',resetAllDefaults);
  if($('open-notice'))$('open-notice').onclick=()=>native('showNotice');
  $('back-to-top').onclick=()=>{$('results-scroll').scrollTo({top:0,behavior:'smooth'})};
  $('compact-search').onclick=()=>revealHomeChrome(true);if($('compact-scan'))$('compact-scan').onclick=()=>{if(!ready||busy())return;native('scan')};
  document.querySelectorAll('[data-mode]').forEach(el=>el.onclick=()=>{if(state.mode===el.dataset.mode)return;state.mode=el.dataset.mode;queueSearch()});document.querySelectorAll('[data-tab]').forEach(el=>el.onclick=()=>switchTab(el.dataset.tab));
  $('scan-button').onclick=()=>{if(!ready||busy())return;$('search-input').blur();native('scan')};$('batch-scan-button').onclick=()=>{if(!ready||busy())return;$('search-input').blur();native('scanWithMode',[true])};
  $('active-database').onclick=()=>switchTab('data');$('import-button').onclick=()=>native('importCsv');$('detail-back').onclick=closeDetail;
  $('advanced-toggle').onclick=openAdvanced;
  $('advanced-close').onclick=()=>closeAdvanced(true);
  $('advanced-form').onsubmit=e=>{e.preventDefault();applyAdvanced()};
  $('advanced-reset').onclick=()=>{hideAdvancedSuggest();suggestMultiMode={};state.advanced=emptyAdvanced();$('advanced-all-fields').checked=false;$('advanced-only-noted').checked=false;$('advanced-missing-phone').checked=false;if($('advanced-status-ok'))$('advanced-status-ok').checked=false;if($('advanced-status-issue'))$('advanced-status-issue').checked=false;renderAdvancedConditions();renderFilterPresets();updateAdvancedUI();requestAdvancedCount(true);$('advanced-add').focus()};
  $('advanced-add').onclick=()=>addCondition();
  $('advanced-all-fields').onchange=()=>{if(!advancedActive())updateAdvancedUI();requestAdvancedCount(true)};
  $('advanced-only-noted').onchange=()=>{renderFilterPresets();requestAdvancedCount(true)};
  $('advanced-missing-phone').onchange=()=>{renderFilterPresets();requestAdvancedCount(true)};
  if($('advanced-status-ok'))$('advanced-status-ok').onchange=()=>{renderFilterPresets();requestAdvancedCount(true)};
  if($('advanced-status-issue'))$('advanced-status-issue').onchange=()=>{renderFilterPresets();requestAdvancedCount(true)};
  $('advanced-sheet-export').onclick=()=>{if(!ready||busy()||!state.databaseId)return;const conds=effectiveAdvancedConditions(true);native('exportFilteredCsv',[state.query.trim(),state.mode,JSON.stringify(conds),!!$('advanced-all-fields').checked||!!state.defaultAllFields,state.databaseId])};
  $('advanced-export').onclick=()=>{if(!ready||busy()||!state.databaseId)return;window.persistState();const conds=effectiveAdvancedConditions(false);native('exportFilteredCsv',[state.query.trim(),state.mode,JSON.stringify(conds),!!(state.advanced&&state.advanced.allFields)||!!state.defaultAllFields,state.databaseId])};
  $('advanced-clear').onclick=clearAdvanced;
  $('advanced-modal').addEventListener('click',e=>{if(e.target===$('advanced-modal'))closeAdvanced(true)});
  $('migrate-cancel').onclick=closeMigrateModal;
  $('migrate-modal').addEventListener('click',e=>{if(e.target===$('migrate-modal'))closeMigrateModal()});
  $('input-modal-cancel').onclick=closeInputModal;
  $('input-modal').addEventListener('click',e=>{if(e.target===$('input-modal'))closeInputModal()});
  $('input-modal-form').onsubmit=e=>{e.preventDefault();const val=String($('input-modal-field').value||'').trim();if(!val){toast('请输入名称');return}const fn=inputModalHandler;closeInputModal();if(fn)fn(val)};
  $('note-modal-cancel').onclick=closeNoteModal;
  $('note-modal').addEventListener('click',e=>{if(e.target===$('note-modal'))closeNoteModal()});
  $('note-modal-clear').onclick=()=>{if(!currentDetail||!ready||busy())return;latestNote=send('saveRecordNoteWithStatus',[Number(currentDetail.id),'','','',state.databaseId]);};
  $('note-modal-form').onsubmit=e=>{e.preventDefault();if(!currentDetail||!ready||busy())return;const phone=String($('note-phone-input').value||'').trim(),remark=String($('note-remark-input').value||'').trim();latestNote=send('saveRecordNoteWithStatus',[Number(currentDetail.id),phone,remark,noteModalStatus,state.databaseId]);};
  document.querySelectorAll('[data-note-status]').forEach(btn=>btn.onclick=()=>{noteModalStatus=String(btn.dataset.noteStatus||'');syncNoteStatusPills();});
  if($('note-phrases'))$('note-phrases').querySelectorAll('[data-phrase]').forEach(btn=>btn.onclick=()=>{
    const phrase=String(btn.dataset.phrase||'').trim(),ta=$('note-remark-input');if(!phrase||!ta)return;
    const cur=String(ta.value||'').trim();
    if(!cur)ta.value=phrase;
    else if(!cur.includes(phrase))ta.value=cur+'；'+phrase;
    ta.focus();
  });
  if($('note-remark-input'))$('note-remark-input').addEventListener('input',renderVisitTagsBar);
  if($('btn-request-missing-perms'))$('btn-request-missing-perms').onclick=()=>{send('requestAllMissingPermissions',[]);};
  if($('btn-open-perm-settings'))$('btn-open-perm-settings').onclick=()=>native('openAppPermissionSettings',[]);
  function bindCustomTagAdder(cat){
    const inp=$('add-tag-'+cat+'-input'),btn=$('add-tag-'+cat+'-btn');
    const doAdd=()=>{
      if(!inp)return;
      const val=String(inp.value||'').trim().slice(0,24);
      if(!val){toast('请输入标签内容');return}
      const cur=getCustomTags();
      if(cur[cat].includes(val)){toast('该标签已存在');inp.value='';return}
      if(cur[cat].length>=24){toast('每类最多保留 24 个标签');return}
      cur[cat].push(val);
      inp.value='';
      setCustomTags(cur,true);
      toast('已添加标签：'+val);
    };
    if(btn)btn.onclick=doAdd;
    if(inp)inp.addEventListener('keydown',e=>{if(e.key==='Enter'){e.preventDefault();doAdd();}});
  }
  ['tool','mount','visit'].forEach(bindCustomTagAdder);
  if($('reset-custom-tags-btn'))$('reset-custom-tags-btn').onclick=()=>openConfirmDialog('恢复默认快捷标签？','将重置工具预警、挂载方位、上门防扑空三类标签为预设列表并同步全班组（已贴在台账上的记录不受影响）。','恢复默认',()=>{
    setCustomTags(DEFAULT_CUSTOM_TAGS,true);
    toast('已恢复默认快捷标签');
  });
  if($('detail-edit-toggle'))$('detail-edit-toggle').onclick=()=>{
    if(!currentDetail)return;
    detailEditMode=!detailEditMode;
    renderDetail(currentDetail);
    toast(detailEditMode?'已进入修改模式，点任一项右侧「修改」':'已退出修改模式');
  };
  function openFieldEditModal(opts){
    if(!currentDetail||!opts||!opts.colKey)return;
    const r=normalize(currentDetail);
    const ovs=(currentDetail.fieldOverrides&&typeof currentDetail.fieldOverrides==='object')?currentDetail.fieldOverrides:{};
    activeFieldEdit=opts;
    $('field-edit-title').textContent='修改 · '+(opts.label||'资料项');
    const isPos=opts.colKey==='boxPos';
    $('field-edit-text-wrap').classList.toggle('hidden',isPos);
    $('field-edit-pos-wrap').classList.toggle('hidden',!isPos);
    const scanBtn=$('field-edit-scan-btn');
    if(scanBtn)scanBtn.classList.toggle('hidden',!(opts.colKey==='asset'||opts.colKey==='boxAsset'));
    const origBox=$('field-edit-orig-box'),origText=$('field-edit-orig-text');
    let hasOrig=false;
    if(isPos){
      const oRow=ovs.boxRow,oCol=ovs.boxColumn;
      if(oRow||oCol){
        hasOrig=true;
        const rOrig=oRow?oRow.origValue:(r.boxRow||'');
        const cOrig=oCol?oCol.origValue:(r.boxColumn||'');
        origText.textContent='原位置：第 '+(rOrig||'—')+' 行 · 第 '+(cOrig||'—')+' 列';
      }
      $('pos-row-input').value=r.boxRow||'1';
      $('pos-col-input').value=r.boxColumn||'1';
    }else{
      const ov=ovs[opts.colKey];
      if(ov){
        hasOrig=true;
        origText.textContent='原导入值：'+(ov.origValue===''?'（空）':ov.origValue);
      }
      $('field-edit-input').value=opts.value==null?'':String(opts.value);
    }
    if(origBox)origBox.classList.toggle('hidden',!hasOrig);
    $('field-edit-modal').classList.remove('hidden');
    setTimeout(()=>{try{if(isPos)$('pos-row-input').focus();else{$('field-edit-input').focus();$('field-edit-input').select();}}catch(e){}},40);
  }
  function stepPosInput(id,delta){
    const el=$(id);if(!el)return;
    const cur=parseInt(el.value,10);
    const base=Number.isFinite(cur)?cur:(delta>0?0:2);
    el.value=String(Math.max(1,Math.min(99,base+delta)));
  }
  if($('pos-row-minus'))$('pos-row-minus').onclick=()=>stepPosInput('pos-row-input',-1);
  if($('pos-row-plus'))$('pos-row-plus').onclick=()=>stepPosInput('pos-row-input',1);
  if($('pos-col-minus'))$('pos-col-minus').onclick=()=>stepPosInput('pos-col-input',-1);
  if($('pos-col-plus'))$('pos-col-plus').onclick=()=>stepPosInput('pos-col-input',1);
  if($('field-edit-scan-btn'))$('field-edit-scan-btn').onclick=()=>native('scanForFieldEdit',[]);
  if($('field-edit-cancel'))$('field-edit-cancel').onclick=()=>{activeFieldEdit=null;$('field-edit-modal').classList.add('hidden');};
  if($('field-edit-modal'))$('field-edit-modal').addEventListener('click',e=>{if(e.target===$('field-edit-modal')){activeFieldEdit=null;$('field-edit-modal').classList.add('hidden');}});
  if($('field-edit-revert-btn'))$('field-edit-revert-btn').onclick=()=>{
    if(!currentDetail||!activeFieldEdit||!ready||busy())return;
    send('revertRecordField',[Number(currentDetail.id),activeFieldEdit.colKey,state.databaseId]);
  };
  if($('field-edit-form'))$('field-edit-form').onsubmit=e=>{
    e.preventDefault();
    if(!currentDetail||!activeFieldEdit||!ready||busy())return;
    if(activeFieldEdit.colKey==='boxPos'){
      const rv=String($('pos-row-input').value||'').trim();
      const cv=String($('pos-col-input').value||'').trim();
      send('updateRecordBoxPosition',[Number(currentDetail.id),rv,cv,state.databaseId]);
    }else{
      const val=String($('field-edit-input').value||'');
      send('updateRecordField',[Number(currentDetail.id),activeFieldEdit.colKey,val,state.databaseId]);
    }
  };
  const bpTagsEditing={tool:false,mount:false};
  function renderBoxProfileTagPickers(){
    const custom=getCustomTags();
    const renderCat=(cat,hostId,title)=>{
      const host=$(hostId);if(!host)return;
      const arr=Array.isArray(custom[cat])?custom[cat]:[];
      const ed=!!bpTagsEditing[cat];
      host.className='ts-jchip-group'+(ed?' editing':'');
      host.innerHTML=arr.map((t,idx)=>'<span class="ts-jchip'+(selectedBoxProfileTags.has(t)?' active':'')+'" data-jchip-idx="'+idx+'" role="button" tabindex="0">'+esc(t)
        +'<button type="button" class="ts-jchip-x" data-jchip-del="'+idx+'" aria-label="删除 '+esc(t)+'">×</button></span>').join('')
        +(ed?'<button type="button" class="ts-jchip-done" data-bp-done="'+cat+'">✓ 完成</button>'
          :'<button type="button" class="ts-jchip-add" data-bp-add="'+cat+'">+ 新增</button>');
      bindJiggleChipGroup(host,{
        editing:ed,
        onEnterEdit:()=>{bpTagsEditing[cat]=true;renderBoxProfileTagPickers();},
        onToggle:idx=>{
          const tag=arr[idx];if(!tag)return;
          if(selectedBoxProfileTags.has(tag))selectedBoxProfileTags.delete(tag);
          else selectedBoxProfileTags.add(tag);
          renderBoxProfileTagPickers();
        },
        onDelete:idx=>{
          const c=getCustomTags();
          if(!Array.isArray(c[cat])||c[cat].length<=1){toast('至少保留 1 个标签');return;}
          const rm=c[cat][idx];
          selectedBoxProfileTags.delete(rm);
          c[cat].splice(idx,1);
          setCustomTags(c,true);
          renderBoxProfileTagPickers();
          toast('已删除标签：'+(rm||''));
        }
      });
      const doneBtn=host.querySelector('[data-bp-done]');
      if(doneBtn)doneBtn.onclick=()=>{bpTagsEditing[cat]=false;renderBoxProfileTagPickers();};
      const addBtn=host.querySelector('[data-bp-add]');
      if(addBtn)addBtn.onclick=()=>openInputModal({title:'新增'+title,desc:'添加后自动同步至班组快捷标签库',placeholder:'标签名称',value:''},val=>{
        const v=String(val||'').trim().slice(0,16);if(!v)return;
        const c=getCustomTags();
        if(!c[cat].includes(v)){c[cat].push(v);setCustomTags(c,true);}
        selectedBoxProfileTags.add(v);
        renderBoxProfileTagPickers();
        toast('已新增并选中：'+v,{type:'success'});
      });
    };
    renderCat('tool','box-tool-tags-wrap','进场/工具标签');
    renderCat('mount','box-mount-tags-wrap','位置/环境标签');
  }
  function openBoxProfileModal(boxKey,existing){
    activeBoxProfileKey=String(boxKey||'').trim();
    if(!activeBoxProfileKey)return;
    bpTagsEditing.tool=false;bpTagsEditing.mount=false;
    const prevTags=existing&&Array.isArray(existing.tags)?existing.tags:[];
    selectedBoxProfileTags=new Set(prevTags.map(x=>String(x||'').trim()).filter(Boolean));
    if($('box-profile-note-input'))$('box-profile-note-input').value=existing&&existing.note?String(existing.note):'';
    renderBoxProfileTagPickers();
    if($('box-profile-modal'))$('box-profile-modal').classList.remove('hidden');
  }
  if($('box-profile-cancel'))$('box-profile-cancel').onclick=()=>$('box-profile-modal').classList.add('hidden');
  if($('box-profile-modal'))$('box-profile-modal').addEventListener('click',e=>{if(e.target===$('box-profile-modal'))$('box-profile-modal').classList.add('hidden');});
  if($('box-profile-clear'))$('box-profile-clear').onclick=()=>{if(!activeBoxProfileKey)return;send('saveBoxProfile',[activeBoxProfileKey,'[]','']);};
  if($('box-profile-form'))$('box-profile-form').onsubmit=e=>{
    e.preventDefault();
    if(!activeBoxProfileKey)return;
    const tagsArr=Array.from(selectedBoxProfileTags);
    const note=String($('box-profile-note-input').value||'').trim();
    send('saveBoxProfile',[activeBoxProfileKey,JSON.stringify(tagsArr),note]);
  };
  if($('box-photo-close'))$('box-photo-close').onclick=()=>$('box-photo-overlay').classList.add('hidden');
  if($('box-photo-overlay'))$('box-photo-overlay').addEventListener('click',e=>{if(e.target===$('box-photo-overlay'))$('box-photo-overlay').classList.add('hidden');});
  if($('box-photo-retake'))$('box-photo-retake').onclick=()=>{if(activeBoxPhotoKey)native('captureBoxPhoto',[activeBoxPhotoKey,true]);};
  if($('box-photo-repick'))$('box-photo-repick').onclick=()=>{if(activeBoxPhotoKey)native('captureBoxPhoto',[activeBoxPhotoKey,false]);};
  if($('box-photo-delete'))$('box-photo-delete').onclick=()=>{if(!activeBoxPhotoKey)return;openConfirmDialog('删除表箱环境实景照？','将同步删除全班组看到的此表箱环境照。','确认删除',()=>send('deleteBoxPhoto',[activeBoxPhotoKey]));};
  function renderDiffModal(){
    const sum=$('diff-summary'),list=$('diff-list');if(!sum||!list||!diffData)return;
    sum.innerHTML='<span>新增 <strong>'+Number(diffData.addedCount||0)+'</strong></span><span>减少 <strong>'+Number(diffData.removedCount||0)+'</strong></span><span>换表 <strong>'+Number(diffData.meterChangedCount||0)+'</strong></span><span>改号 <strong>'+Number(diffData.phoneChangedCount||0)+'</strong></span>';
    document.querySelectorAll('[data-diff-tab]').forEach(btn=>{const act=btn.dataset.diffTab===diffActiveTab;btn.classList.toggle('active',act);});
    const rows=Array.isArray(diffData[diffActiveTab])?diffData[diffActiveTab]:[];
    list.innerHTML=rows.length?rows.map(r=>'<div class="diff-row"><strong>'+esc(r.name||'未填户名')+' · '+esc(r.account||'—')+'</strong><small>'+(diffActiveTab==='meterChanged'?'旧表 '+esc(r.oldAsset||'—')+' → 新表 '+esc(r.newAsset||'—'):diffActiveTab==='phoneChanged'?'旧号 '+esc(r.oldPhone||'—')+' → 新号 '+esc(r.newPhone||'—'):'电表 '+esc(r.asset||'—')+(r.area?' · '+esc(r.area):''))+'</small></div>').join(''):'<div class="migrate-empty">此项无差异记录</div>';
  }
  if($('export-notes-backup'))$('export-notes-backup').onclick=()=>{if(!ready||busy()||!state.databaseId)return;native('exportNoteBackup',[state.databaseId]);};
  if($('import-notes-backup'))$('import-notes-backup').onclick=()=>{if(!ready||busy()||!state.databaseId)return;native('importNoteBackup',[state.databaseId]);};
  if($('open-metercheck-btn'))$('open-metercheck-btn').onclick=()=>{native('openMeterCheck',['',state.databaseId||'']);};
  if($('open-diff-modal'))$('open-diff-modal').onclick=()=>{
    if(!ready||busy()||!state.databaseId)return;
    const others=(allDatabases||[]).filter(d=>String(d.id)!==state.databaseId);
    if(!others.length){toast('本机至少需要两个数据库才能对比差异');return}
    const sel=$('diff-old-select');
    sel.innerHTML=others.map(d=>'<option value="'+esc(d.id)+'">'+esc(d.name)+'（'+Number(d.count||0)+' 条）</option>').join('');
    diffActiveTab='added';diffData=null;$('diff-summary').innerHTML='正在比对…';$('diff-list').innerHTML='';
    $('diff-modal').classList.remove('hidden');
    latestDiff=send('compareDatabases',[sel.value,state.databaseId]);
  };
  if($('diff-old-select'))$('diff-old-select').onchange=()=>{if(!state.databaseId)return;diffData=null;$('diff-summary').innerHTML='正在比对…';$('diff-list').innerHTML='';latestDiff=send('compareDatabases',[$('diff-old-select').value,state.databaseId]);};
  document.querySelectorAll('[data-diff-tab]').forEach(btn=>btn.onclick=()=>{diffActiveTab=btn.dataset.diffTab||'added';renderDiffModal();});
  if($('diff-cancel'))$('diff-cancel').onclick=()=>$('diff-modal').classList.add('hidden');
  if($('diff-modal'))$('diff-modal').addEventListener('click',e=>{if(e.target===$('diff-modal'))$('diff-modal').classList.add('hidden')});
  if($('diff-export-csv'))$('diff-export-csv').onclick=()=>{if(!state.databaseId||!$('diff-old-select').value)return;native('exportDiffCsv',[$('diff-old-select').value,state.databaseId]);};

  function closeDetailCopyMenu(){if($('detail-copy-menu'))$('detail-copy-menu').classList.add('hidden');if($('detail-copy-toggle'))$('detail-copy-toggle').setAttribute('aria-expanded','false');}
  document.addEventListener('click',e=>{const cm=$('detail-copy-menu'),cb=$('detail-copy-toggle');if(cm&&!cm.classList.contains('hidden')&&!cm.contains(e.target)&&(!cb||!cb.contains(e.target)))closeDetailCopyMenu();});
  $('copy-brief').onclick=()=>{closeDetailCopyMenu();copy(briefCopyText(),'简要信息已复制');};if($('copy-verify-summary'))$('copy-verify-summary').onclick=()=>{closeDetailCopyMenu();copy(verifySummaryCopyText(),'现场核查摘要已复制');};$('copy-all').onclick=()=>{closeDetailCopyMenu();if(!currentDetail)return;const r=normalize(currentDetail),fields=detailFields(currentDetail);let entries=[{label:'户名',value:r.name},{label:'户号',value:r.account},{label:'资产号',value:r.asset},{label:'台区',value:r.area}];if(r.boxAsset){entries.push({label:'表箱资产号',value:r.boxAsset});entries.push({label:'箱内位置',value:boxPosition(r)})}fields.forEach(f=>{if(!entries.some(x=>x.label===f.label))entries.push(f)});if(r.phone&&!fields.some(f=>samePhoneField(f,r.phone)))entries.push({label:entries.some(f=>f.label==='联系电话')?'快速拨号号码':'联系电话',value:r.phone});if(currentDetail.notePhone)entries.push({label:'备用电话',value:currentDetail.notePhone});if(currentDetail.noteRemark)entries.push({label:'本地备注',value:currentDetail.noteRemark});copy(entries.map(f=>f.label+'：'+(f.value||'—')).join('\n'))};
  $('clear-history').onclick=()=>openConfirmDialog('清空最近查询？','清空后无法恢复。<br>本地用户数据库不受影响。','确认清空',()=>{if(ready&&state.databaseId&&!busy())send('clearHistory',[state.databaseId])});$('confirm-cancel').onclick=()=>{confirmHandler=null;$('confirm-modal').classList.add('hidden')};$('confirm-clear').onclick=()=>{const fn=confirmHandler;confirmHandler=null;$('confirm-modal').classList.add('hidden');if(fn)fn()};
  document.querySelectorAll('[data-provider]').forEach(el=>el.onclick=()=>selectProvider(el.dataset.provider));$('save-sponsor').onclick=saveSponsor;$('save-sponsor-large').onclick=saveSponsor;$('qr-close').onclick=()=>$('qr-overlay').classList.add('hidden');bindQrLongPress($('sponsor-qr'),true);bindQrLongPress($('qr-large'),false);$('open-licenses').onclick=()=>native('showLicenses');
  let scrollTimer,chromePullStart=null;
  $('results-scroll').addEventListener('scroll',()=>{updateHomeChromeOnScroll();updateBackToTop();clearTimeout(scrollTimer);scrollTimer=setTimeout(()=>{state.scroll=$('results-scroll').scrollTop;save()},100)},{passive:true});
  $('results-scroll').addEventListener('touchstart',e=>{chromePullStart=homeChromeCollapsed&&$('results-scroll').scrollTop<=0&&e.touches.length===1?e.touches[0].clientY:null},{passive:true});
  $('results-scroll').addEventListener('touchmove',e=>{if(chromePullStart!==null&&homeChromeCollapsed&&e.touches.length===1&&e.touches[0].clientY-chromePullStart>36){chromePullStart=null;revealHomeChrome(false)}},{passive:true});
  $('results-scroll').addEventListener('touchend',()=>{chromePullStart=null},{passive:true});
  $('results-scroll').addEventListener('touchcancel',()=>{chromePullStart=null},{passive:true});
  window.addEventListener('pagehide',save);window.addEventListener('keydown',e=>{if(e.key==='Escape')window.handleBack()});
  function devFieldVal(raw,index,fields){
    const f=(fields||[]).find(x=>Number(x.index)===Number(index)),label=f?f.label:'';
    if(Array.isArray(raw.fields)){const hit=raw.fields.find(x=>x.label===label);if(hit)return String(hit.value||'');}
    if(label&&raw[label]!=null)return String(raw[label]);
    const r=normalize(raw);
    if(['户号','用户编号','客户编号'].includes(label))return r.account;
    if(['户名','用户名称','客户名称'].includes(label))return r.name;
    if(['台区','台区名称','标准台区名称'].includes(label))return r.area;
    if(['电表资产号','电能表资产号','资产号'].includes(label))return r.asset;
    if(['表箱资产号','电表箱资产号','表箱号'].includes(label))return r.boxAsset;
    return '';
  }
  function devMatchesAdv(raw,conds,fields){
    return (conds||[]).every(c=>{
      if(Number(c.i)===-2&&c.op==='hasNote')return !!(raw.noteRemark||raw.notePhone);
      if(Number(c.i)===-3&&c.op==='missingPhone')return !String(raw.phone||'').trim();
      if(Number(c.i)===-4&&c.op==='missingBoxPos')return !!String(raw.boxAsset||'').trim()&&(!String(raw.boxRow||'').trim()||!String(raw.boxColumn||'').trim());
      if(Number(c.i)===-5&&c.op==='statusOk')return String(raw.noteStatus||'')==='ok';
      if(Number(c.i)===-6&&c.op==='statusIssue')return String(raw.noteStatus||'')==='issue';
      const v=devFieldVal(raw,c.i,fields),trim=v.trim(),low=v.toLowerCase();
      if(c.op==='empty')return !trim;
      if(c.op==='notEmpty')return !!trim;
      const vals=[].concat(Array.isArray(c.vs)?c.vs:[]).concat(c.v?[String(c.v).trim()]:[]).filter(Boolean);
      if(!vals.length)return true;
      if(c.op==='equals')return vals.some(x=>trim.toLowerCase()===x.toLowerCase());
      if(c.op==='notEquals')return vals.every(x=>trim.toLowerCase()!==x.toLowerCase());
      if(c.op==='notContains')return vals.every(x=>!low.includes(x.toLowerCase()));
      return vals.some(x=>low.includes(x.toLowerCase()));
    });
  }
  function devFilterRows(all,q,mode,conds,allFields,fields){
    let matches=all.filter(raw=>devMatchesAdv(raw,conds,fields));
    const toks=String(q||'').trim().split(/\s+/).filter(Boolean);
    if(toks.length){
      matches=matches.filter(raw=>{
        const r=normalize(raw);
        const hay=mode==='boxExact'?[r.boxAsset]:mode==='all'?[r.name,r.account,r.asset,r.area,raw.noteRemark||'',raw.notePhone||''].concat(allFields&&Array.isArray(raw.fields)?raw.fields.map(x=>x.value):[]):[r[mode]||r.asset];
        return toks.every(tok=>hay.some(x=>String(x||'').toLowerCase().includes(tok.toLowerCase())));
      }).map(raw=>{
        if(!allFields||!Array.isArray(raw.fields))return raw;
        const hits=[];
        toks.forEach(tok=>raw.fields.forEach(f=>{if(hits.length<2&&String(f.value||'').toLowerCase().includes(tok.toLowerCase())&&!hits.some(h=>h.label===f.label))hits.push({label:f.label,value:f.value});}));
        return hits.length?Object.assign({},raw,{matchedFields:hits}):raw;
      });
    }
    return matches;
  }
  function dev(method,args){const all=window.DEV_DATA.items||window.DEV_DATA.rows||[],fields=window.DEV_DATA.stats&&window.DEV_DATA.stats.fields||[],id=args[args.length-1];let data,type;
    if(method==='search'){const [q,mode,limit,offset]=args;const matches=mode==='tail'?all.filter(m=>{const r=normalize(m),s=String(q||'').trim().toLowerCase();return (r.asset&&r.asset.toLowerCase().endsWith(s))||(r.boxAsset&&r.boxAsset.toLowerCase().endsWith(s));}):devFilterRows(all,q,mode,[],false,fields);const exactBox=(mode==='boxExact'||mode==='scan')&&matches.length>0&&matches.every(m=>normalize(m).boxAsset&&normalize(m).boxAsset.toLowerCase()===String(q).trim().toLowerCase());data={items:matches.slice(offset,offset+limit),total:matches.length,hasMore:offset+limit<matches.length,matchType:mode==='tail'?'tail':(exactBox?'box':''),boxAsset:exactBox?normalize(matches[0]).boxAsset:''};type='search'}
    else if(method==='startVoiceSearch'){toast('桌面预览模式：安装到手机后可调用系统语音识别');return}
    else if(method==='searchAdvanced'){const [q,mode,limit,offset,filtersJson,allFields]=args;let conds=[];try{conds=JSON.parse(filtersJson||'[]')}catch(e){}const matches=devFilterRows(all,q,mode,conds,!!allFields,fields);data={items:matches.slice(offset,offset+limit),total:matches.length,hasMore:offset+limit<matches.length};type='search'}
    else if(method==='countAdvanced'){const [q,mode,filtersJson,allFields]=args;let conds=[];try{conds=JSON.parse(filtersJson||'[]')}catch(e){}data={total:devFilterRows(all,q,mode,conds,!!allFields,fields).length};type='advCount'}
    else if(method==='suggestFieldValues'){const [fieldIndex,q,limit]=args;const needle=String(q||'').trim().toLowerCase(),counts=new Map();all.forEach(raw=>{const v=devFieldVal(raw,fieldIndex,fields).trim();if(!v)return;if(!needle||v.toLowerCase().includes(needle))counts.set(v,(counts.get(v)||0)+1)});const list=Array.from(counts.entries()).map(([value,count])=>({value,count})).sort((a,b)=>{if(needle){const ta=a.value.toLowerCase()===needle?0:a.value.toLowerCase().startsWith(needle)?1:2,tb=b.value.toLowerCase()===needle?0:b.value.toLowerCase().startsWith(needle)?1:2;if(ta!==tb)return ta-tb}return b.count-a.count||a.value.length-b.value.length||a.value.localeCompare(b.value)});data={fieldIndex,query:String(q||'').trim(),totalMatches:list.length,items:list.slice(0,limit||30)};type='suggest'}
    else if(method==='searchBatchScan'){let codes=[];try{codes=JSON.parse(args[0]||'[]')}catch(e){}const seen=new Set(),matched=[],unmatched=[];codes.forEach(c=>{const s=String(c||'').trim();if(!s||seen.has(s))return;seen.add(s);const hit=all.filter(raw=>{const r=normalize(raw);return r.asset===s||r.boxAsset===s||(s.length>=4&&s.length<=8&&r.asset&&r.asset.endsWith(s))});if(hit.length)hit.forEach(h=>{if(!matched.includes(h))matched.push(h)});else unmatched.push(s)});const boxAudits=[];const boxMap=new Map();matched.forEach(h=>{const b=normalize(h).boxAsset;if(b){if(!boxMap.has(b))boxMap.set(b,new Set());boxMap.get(b).add(String(h.id));}});boxMap.forEach((scannedIds,b)=>{const full=all.filter(raw=>normalize(raw).boxAsset===b);const missingMeters=full.filter(raw=>!scannedIds.has(String(raw.id))).map(raw=>({id:raw.id,name:normalize(raw).name,assetTail:String(normalize(raw).asset||'').slice(-5),boxRow:normalize(raw).boxRow,boxColumn:normalize(raw).boxColumn}));boxAudits.push({boxAsset:b,totalInBox:full.length,scannedCount:full.length-missingMeters.length,missingCount:missingMeters.length,missingMeters});});data={databaseId:'demo',items:matched,total:matched.length,hasMore:false,matchType:'batch',totalScanned:seen.size,matchedBoxes:boxAudits.map(a=>({boxAsset:a.boxAsset,count:a.totalInBox})),boxAudits,unmatched};type='batchScan'}
    else if(method==='saveRecordNote'||method==='saveRecordNoteWithStatus'){const recId=args[0],phone=args[1],remark=args[2],status=method==='saveRecordNoteWithStatus'?args[3]:'';const hit=all.find(r=>String(r.id)===String(recId));if(hit){hit.notePhone=phone||'';hit.noteRemark=remark||'';hit.noteStatus=status||'';}data=hit||null;type='noteSaved'}
    else if(method==='searchOtherDatabases'){data=window.DEV_DATA.otherDbMatches||[];type='otherDbMatches'}
    else if(method==='compareDatabases'){data=window.DEV_DATA.diffResult||{addedCount:0,removedCount:0,meterChangedCount:0,phoneChangedCount:0,added:[],removed:[],meterChanged:[],phoneChanged:[]};type='diffResult'}
    else if(method==='exportNoteBackup'||method==='importNoteBackup'||method==='exportDiffCsv'){toast('桌面预览模式：安装到手机后可导出/导入');return}
    else if(method==='renameDatabase'){const [dbId,newName]=args;if(window.DEV_DATA.stats)window.DEV_DATA.stats.databaseName=newName;data=Object.assign({databaseId:'demo',databaseName:newName,count:all.length,source:'演示数据.csv',updatedAt:Date.now(),isDemo:true},window.DEV_DATA.stats||{});type='renameDatabase'}
    else if(method==='loadFilterPresets'){data=window.DEV_DATA.presets||[];type='presets'}
    else if(method==='saveFilterPresets'){try{window.DEV_DATA.presets=JSON.parse(args[1]||'[]')}catch(e){window.DEV_DATA.presets=[]}data=window.DEV_DATA.presets;type='presets'}
    else if(method==='getDiagnostics'){const boxes=new Set(all.map(r=>normalize(r).boxAsset).filter(Boolean));const areaMap=new Map();all.forEach(r=>{const a=normalize(r).area;if(a)areaMap.set(a,(areaMap.get(a)||0)+1)});const topAreas=Array.from(areaMap.entries()).map(([area,count])=>({area,count})).sort((a,b)=>b.count-a.count);data={databaseId:'demo',totalRecords:all.length,distinctBoxes:boxes.size,missingPhoneCount:all.filter(r=>!normalize(r).phone).length,missingBoxPosCount:all.filter(r=>normalize(r).boxAsset&&(!normalize(r).boxRow||!normalize(r).boxColumn)).length,noteCount:all.filter(r=>r.noteRemark||r.notePhone).length,topAreas,duplicatePosBoxes:[]};type='diagnostics'}
    else if(method==='migrateNotes'){data={migrated:0,skipped:0,unmatched:0};type='notesMigrated'}
    else if(method==='getNativeSettings'){data=Object.assign({scanBeepEnabled:true,scanSoundLoud:true,scanAudioStream:'media',scanVibrateEnabled:true,scanDefaultTorch:false,scanCloseupZoom:false,autoCheckUpdate:true,scanTtsEnabled:true,scanTtsFields:'name,tail',scanTtsTailLen:5,autoScanGps:true,webDavConfigured:false,webDavUrl:'',webDavUser:'',webDavPassMasked:'',webDavHasKey:false,webDavAutoSync:true,webDavLastSyncAt:0,webDavAuthor:'',webDavPendingUpload:false,amapKey:'',amapKeySet:false,amapKeyMasked:'',batchCooldownMs:1800,preserveOnBackground:true,mediaMuted:false,streamMuted:false,streamPercent:80,alarmStream:false},window.DEV_DATA.nativeSettings||{});type='nativeSettings'}
    else if(method==='saveNativeSettings'){try{window.DEV_DATA.nativeSettings=Object.assign({scanBeepEnabled:true,scanSoundLoud:true,scanAudioStream:'media',scanVibrateEnabled:true,scanDefaultTorch:false,scanCloseupZoom:false,autoCheckUpdate:true,scanTtsEnabled:true,scanTtsFields:'name,tail',scanTtsTailLen:5,autoScanGps:true,webDavConfigured:false,webDavUrl:'',webDavUser:'',webDavPassMasked:'',webDavHasKey:false,webDavAutoSync:true,webDavLastSyncAt:0,webDavAuthor:'',webDavPendingUpload:false,amapKey:'',amapKeySet:false,amapKeyMasked:'',batchCooldownMs:1800,preserveOnBackground:true,mediaMuted:false,streamMuted:false,streamPercent:80,alarmStream:false},window.DEV_DATA.nativeSettings||{},JSON.parse(args[0]||'{}'));}catch(e){}data=window.DEV_DATA.nativeSettings;type='nativeSettings'}
    else if(method==='resetNativeSettings'){window.DEV_DATA.nativeSettings={scanBeepEnabled:true,scanSoundLoud:true,scanAudioStream:'media',scanVibrateEnabled:true,scanDefaultTorch:false,scanCloseupZoom:false,autoCheckUpdate:true,scanTtsEnabled:true,scanTtsFields:'name,tail',scanTtsTailLen:5,autoScanGps:true,webDavConfigured:false,webDavUrl:'',webDavUser:'',webDavPassMasked:'',webDavHasKey:false,webDavAutoSync:true,webDavLastSyncAt:0,webDavAuthor:'',webDavPendingUpload:false,amapKey:'',amapKeySet:false,amapKeyMasked:'',batchCooldownMs:1800,preserveOnBackground:true,mediaMuted:false,streamMuted:false,streamPercent:80,alarmStream:false};data=window.DEV_DATA.nativeSettings;type='nativeSettings'}
    else if(method==='checkUpdate'){data={status:'latest',versionCode:23,versionName:'3.1.0',currentVersionName:'3.1.0'};type='updateChecked'}
    else if(method==='openPgyerPage'){toast('将在浏览器打开蒲公英下载页：https://www.pgyer.com/diannengbiaosucha');return}
    else if(method==='getAppLockStatus'){data=window.DEV_DATA.appLock||{enabled:false,biometric:true,biometricSupported:true};type='appLockStatus'}
    else if(method==='enableAppLock'){window.DEV_DATA.appLock={enabled:true,biometric:!!args[1],biometricSupported:true};data=window.DEV_DATA.appLock;type='appLockStatus'}
    else if(method==='disableAppLock'){window.DEV_DATA.appLock={enabled:false,biometric:false,biometricSupported:true};data=window.DEV_DATA.appLock;type='appLockStatus'}
    else if(method==='getCrashStatus'){data={count:0,latestPreview:''};type='crashStatus'}
    else if(method==='clearCrashLogs'){data={cleared:0};type='crashCleared'}
    else if(method==='shareFeedback'||method==='navigateTo'||method==='captureEvidencePhoto'||method==='shareEvidencePhoto'||method==='dismissRemoteNotice'||method==='openSafeUrl'||method==='speakScanResult'||method==='exportTaskReportZip'){toast('桌面预览模式：安装到手机后生效');return}
    else if(method==='saveAmapKey'){data={set:!!args[0]};type='amapKeySaved'}
    else if(method==='testAmapKey'){data={ok:true,message:'高德 Key 测试通过（桌面预览）'};type='amapKeyTested'}
    else if(method==='listNearbyBoxes'){data={hasOrigin:true,items:[]};type='nearbyBoxes'}
    else if(method==='listTasks'||method==='clearTasks'){const list=window.DEV_DATA.tasks||[];data={items:list,total:list.length,doneCount:list.filter(x=>x.noteStatus).length,okCount:0,issueCount:0};type='tasksList'}
    else if(method==='toggleFavorite'){const hit=all.find(r=>String(r.id)===String(args[0]));if(hit)hit.isFavorite=!hit.isFavorite;data={recordId:args[0],isFavorite:!!(hit&&hit.isFavorite)};type='favoriteToggled'}
    else if(method==='listFavorites'){data=all.filter(r=>r.isFavorite);type='favoritesList'}
    else if(method==='listAreaStats'){const q=String(args[1]||'').trim().toLowerCase(),m=new Map();all.forEach(raw=>{const r=normalize(raw),a=r.area||'未填台区';if(q&&!a.toLowerCase().includes(q))return;if(!m.has(a))m.set(a,{area:a,totalCount:0,boxCount:0,locatedBoxCount:0,okCount:0,issueCount:0,notedCount:0});const e=m.get(a);e.totalCount++;if(r.boxAsset)e.boxCount++;if(raw.noteStatus==='ok')e.okCount++;else if(raw.noteStatus)e.issueCount++;});const items=Array.from(m.values());data={databaseId:'demo',totalAreas:items.length,items};type='areaStats'}
    else if(method==='updateEvidencePhotoCaption'){data={id:args[0],caption:args[1]||''};type='photoCaptionUpdated'}
    else if(method==='listSnapshots'){data=[];type='snapshotsList'}
    else if(method==='createManualSnapshot'){data={snapshot:{snapshotId:'snap-demo',datasetName:'演示数据库',recordCount:all.length,reason:'手动安全快照',createdAt:Date.now(),sizeBytes:2048},snapshots:[{snapshotId:'snap-demo',datasetName:'演示数据库',recordCount:all.length,reason:'手动安全快照',createdAt:Date.now(),sizeBytes:2048}]};type='snapshotCreated'}
    else if(method==='importMergeCsv'){toast('桌面预览模式：安装到手机后可增量合并');return}
    else if(method==='toggleTaskItem'){data={inTask:true,totalTasks:1};type='taskToggled'}
    else if(method==='importTaskList'){data={added:1,alreadyIn:0,unmatched:0,totalTasks:1};type='tasksImported'}
    else if(method==='testScanSound'){const isAlarm=window.DEV_DATA.nativeSettings&&window.DEV_DATA.nativeSettings.scanAudioStream==='alarm';data={played:true,engine:'soundpool',alarmStream:!!isAlarm,volumePercent:80,muted:false,mediaMuted:false};type='soundTested';toast('安装到手机后可播放户外提示音与震动')}
    else if(method==='clearImportCache'){data={clearedFiles:0,freedBytes:0};type='cacheCleared'}
    else if(method==='getPermissionsStatus'||method==='requestAllMissingPermissions'){data={camera:true,location:true,audio:true,storage:true,allGranted:true};type='permissionsStatus'}
    else if(method==='openAppPermissionSettings'||method==='scanForFieldEdit'||method==='captureBoxPhoto'){toast('桌面预览模式：安装到手机后生效');return}
    else if(method==='loadCustomTagsSync'){data=window.DEV_DATA.customFieldTags||null;type='customTagsLoaded'}
    else if(method==='saveCustomTagsSync'){try{window.DEV_DATA.customFieldTags=JSON.parse(args[0]||'{}')}catch(e){}data={ok:true};type='customTagsSaved'}
    else if(method==='updateRecordField'){const [recId,colKey,val]=args;const hit=all.find(r=>String(r.id)===String(recId));if(hit){if(!hit.fieldOverrides)hit.fieldOverrides={};hit.fieldOverrides[colKey]={origValue:hit[colKey]||'',newValue:val,updatedAt:Date.now(),author:''};if(!String(colKey).startsWith('raw:'))hit[colKey]=val;}data=hit||null;type='recordFieldUpdated'}
    else if(method==='updateRecordBoxPosition'){const [recId,rv,cv]=args;const hit=all.find(r=>String(r.id)===String(recId));if(hit){if(!hit.fieldOverrides)hit.fieldOverrides={};hit.fieldOverrides.boxRow={origValue:hit.boxRow||'',newValue:rv,updatedAt:Date.now(),author:''};hit.fieldOverrides.boxColumn={origValue:hit.boxColumn||'',newValue:cv,updatedAt:Date.now(),author:''};hit.boxRow=rv;hit.boxColumn=cv;}data=hit||null;type='recordFieldUpdated'}
    else if(method==='revertRecordField'){const [recId,colKey]=args;const hit=all.find(r=>String(r.id)===String(recId));if(hit&&hit.fieldOverrides){if(colKey==='boxPos'){if(hit.fieldOverrides.boxRow)hit.boxRow=hit.fieldOverrides.boxRow.origValue;if(hit.fieldOverrides.boxColumn)hit.boxColumn=hit.fieldOverrides.boxColumn.origValue;delete hit.fieldOverrides.boxRow;delete hit.fieldOverrides.boxColumn;}else if(hit.fieldOverrides[colKey]){if(!String(colKey).startsWith('raw:'))hit[colKey]=hit.fieldOverrides[colKey].origValue;delete hit.fieldOverrides[colKey];}}data=hit||null;type='recordFieldUpdated'}
    else if(method==='saveBoxProfile'){const [bk,tj,note]=args;let tags=[];try{tags=JSON.parse(tj||'[]')}catch(e){}data={boxAsset:bk,tags,note,updatedAt:Date.now(),author:''};type='boxProfileSaved'}
    else if(method==='getBoxSharedSummary'){data={boxAsset:args[0]||''};type='boxSharedSummary'}
    else if(method==='deleteBoxPhoto'){data={boxAsset:args[0]||'',deleted:true};type='boxPhotoDeleted'}
    else if(method==='recordLiveScanFootprint'){data={scannedAt:Date.now(),author:''};type='scanFootprintRecorded'}
    else if(method==='showNotice'){toast('使用说明与免责声明（安装后点击可弹出）');return}
    else if(method==='setAppearance'||method==='exportFilteredCsv'||method==='exportBatchScanCsv'){if(method==='exportFilteredCsv'||method==='exportBatchScanCsv')toast('已准备导出 CSV（桌面预览模式）');return}
    else if(method==='loadState'){data=window.DEV_DATA.state||{};type='state'}else if(method==='saveState'){try{window.DEV_DATA.state=JSON.parse(args[0]||'{}')}catch(e){}return}else if(method==='getDatabases'){const dbName=(window.DEV_DATA.stats&&window.DEV_DATA.stats.databaseName)||'演示数据库';data=[{id:'demo',name:dbName,count:all.length,active:true,isDemo:true}];type='databases'}else if(method==='saveSponsorImage'){data={provider:args[0],message:'在安卓 App 内可保存到相册'};type='saveImage'}else if(method==='getStats'){data=Object.assign({databaseId:'demo',databaseName:'演示数据库',count:all.length,source:'演示数据.csv',updatedAt:Date.now(),isDemo:true},window.DEV_DATA.stats||{});type='stats'}else if(method==='getDetail'){data=all.find(r=>String(r.id)===String(args[0]));type='detail'}else if(method==='getHistory'){data=window.DEV_DATA.history||[];type='history'}else if(method==='clearHistory'){window.DEV_DATA.history=[];data={};type='clearHistory'}else if(method==='copy'){return}else if(method==='recordHistory'){return}else if(method==='dial'){toast('安装到手机后即可打开系统拨号界面');return}else if(method==='scan'||method==='scanWithMode'){toast('安装到手机后即可使用相机扫码');return}else{toast('安装到手机后即可导入 CSV / Excel');return}setTimeout(()=>window.NativeResult({id,type,data}),60)
  }
  /* --- v4.5.0 Coordinate math (exact WGS-84 <-> GCJ-02 iterative inverse) --- */
  const _PI=Math.PI,_A=6378245.0,_EE=0.00669342162296594323;
  function _outCN(lat,lng){return lng<72.004||lng>137.8347||lat<0.8293||lat>55.8271;}
  function _tLat(x,y){let r=-100+2*x+3*y+0.2*y*y+0.1*x*y+0.2*Math.sqrt(Math.abs(x));r+=(20*Math.sin(6*x*_PI)+20*Math.sin(2*x*_PI))*2/3;r+=(20*Math.sin(y*_PI)+40*Math.sin(y/3*_PI))*2/3;r+=(160*Math.sin(y/12*_PI)+320*Math.sin(y*_PI/30))*2/3;return r;}
  function _tLng(x,y){let r=300+x+2*y+0.1*x*x+0.1*x*y+0.1*Math.sqrt(Math.abs(x));r+=(20*Math.sin(6*x*_PI)+20*Math.sin(2*x*_PI))*2/3;r+=(20*Math.sin(x*_PI)+40*Math.sin(x/3*_PI))*2/3;r+=(150*Math.sin(x/12*_PI)+300*Math.sin(x/30*_PI))*2/3;return r;}
  function wgs2gcj(wLat,wLng){if(_outCN(wLat,wLng))return[wLat,wLng];let dl=_tLat(wLng-105,wLat-35),dg=_tLng(wLng-105,wLat-35);const rl=wLat/180*_PI;let m=Math.sin(rl);m=1-_EE*m*m;const sm=Math.sqrt(m);dl=(dl*180)/((_A*(1-_EE))/(m*sm)*_PI);dg=(dg*180)/(_A/sm*Math.cos(rl)*_PI);return[wLat+dl,wLng+dg];}
  function gcj2wgs(gLat,gLng){if(_outCN(gLat,gLng))return[gLat,gLng];let wl=gLat,wg=gLng;for(let i=0;i<6;i++){const g=wgs2gcj(wl,wg);const dl=g[0]-gLat,dg=g[1]-gLng;wl-=dl;wg-=dg;if(Math.abs(dl)<1e-9&&Math.abs(dg)<1e-9)break;}return[wl,wg];}
  function havM(aLat,aLng,bLat,bLng){const R=6371000,rd=Math.PI/180,dl=(bLat-aLat)*rd,dg=(bLng-aLng)*rd,h=Math.sin(dl/2)**2+Math.cos(aLat*rd)*Math.cos(bLat*rd)*Math.sin(dg/2)**2;return 2*R*Math.asin(Math.sqrt(Math.min(1,h)));}

  /* --- v4.5.0 Live GNSS Multi-Frame Convergence Modal --- */
  let gnssCtx=null,gnssLastFix=null;
  function openGnssModal(ctx){
    gnssCtx=ctx||{targetMode:'detail'};
    gnssLastFix=null;
    const modal=$('gnss-modal');if(!modal)return;
    modal.classList.remove('hidden');
    $('gnss-acc-big').textContent='搜星中…';
    $('gnss-meta-line').textContent='正在等待纯卫星（GPS/北斗）信号，已屏蔽基站粗定位';
    $('gnss-bar-fill').style.width='8%';
    $('gnss-lock-btn').disabled=true;
    if(window.TSBridge&&window.TSBridge.available()){
      window.TSBridge.call('location.startConverge',gnssCtx).catch(e=>{
        $('gnss-acc-big').textContent='无法定位';
        $('gnss-meta-line').textContent=e.message||'请检查定位权限';
      });
    }
  }
  function cancelGnssModal(){
    if($('gnss-modal'))$('gnss-modal').classList.add('hidden');
    if(window.TSBridge&&window.TSBridge.available())window.TSBridge.call('location.cancelConverge',{}).catch(()=>{});
  }
  function handleGnssProgressEvent(err,data){
    if(err){
      if($('gnss-acc-big'))$('gnss-acc-big').textContent='提示';
      if($('gnss-meta-line'))$('gnss-meta-line').textContent=String(err);
      return;
    }
    if(!data)return;
    const cnt=Number(data.count||0),tgt=Math.max(1,Number(data.target||5));
    const acc=Number(data.accuracy||0),sats=Number(data.usedSats||0),bds=Number(data.beidouSats||0);
    if(acc>0){
      gnssLastFix={lat:Number(data.lat),lng:Number(data.lng),accuracy:acc};
      if($('gnss-acc-big'))$('gnss-acc-big').textContent='±'+acc.toFixed(1)+' m';
      if($('gnss-lock-btn'))$('gnss-lock-btn').disabled=false;
    }
    if($('gnss-meta-line'))$('gnss-meta-line').textContent='已采 '+cnt+'/'+tgt+' 帧 · 可见 '+Number(data.totalSats||0)+' 颗 / 解算 '+sats+' 颗（北斗 '+bds+' 颗）';
    const pct=Math.min(100,Math.max(10,Math.round((cnt/tgt)*100)));
    if($('gnss-bar-fill'))$('gnss-bar-fill').style.width=pct+'%';
  }
  function handleGnssConvergedEvent(data){
    if($('gnss-modal'))$('gnss-modal').classList.add('hidden');
    if(!data)return;
    if(data.targetMode==='survey'&&svBox){
      saveSurveyBoxPatch({lat:Number(data.lat),lng:Number(data.lng),accuracy:Number(data.accuracy||3),locSource:data.locSource||'gnss',locLabel:''});
      toast('表箱已定位：±'+Number(data.accuracy||3).toFixed(1)+'m',{type:'success'});
    }else if(data.targetMode==='pin'){
      pinState.origWgs=[Number(data.lat),Number(data.lng)];
      pinState.hintSource=data.locSource==='network'?'network_hint':'warm_gps';
      pinState.centerDisp=pinState.layer==='esri_sat'?[Number(data.lat),Number(data.lng)]:wgs2gcj(Number(data.lat),Number(data.lng));
      renderPinTiles();
      if(data.locSource==='network'&&data.upgrading){
        toast('已定位到附近（±'+Math.round(Number(data.accuracy||30))+'m）· 后台搜星升精中');
      }
    }
  }
  if($('gnss-lock-btn'))$('gnss-lock-btn').onclick=()=>{
    if(window.TSBridge&&window.TSBridge.available())window.TSBridge.call('location.lockNow',{}).catch(()=>{});
  };
  if($('gnss-cancel-btn'))$('gnss-cancel-btn').onclick=()=>cancelGnssModal();
  if($('gnss-pin-btn'))$('gnss-pin-btn').onclick=()=>{
    const ctx=gnssCtx||{targetMode:'detail'};
    cancelGnssModal();
    if(gnssLastFix&&gnssLastFix.lat){
      openPinTuner(Object.assign({},ctx,{lat:gnssLastFix.lat,lng:gnssLastFix.lng,hintSource:'warm_gps'}));
    }else if(ctx.lat&&ctx.lng&&Math.abs(ctx.lat)>0.0001){
      openPinTuner(Object.assign({},ctx,{hintSource:'saved'}));
    }else{
      openSmartPinTuner(ctx);
    }
  };

  /* --- v4.5.0 Interactive Satellite Pin Tuner (z=15..20, overzoom at 19/20) --- */
  const pinState={ctx:null,layer:'qq_sat',zoom:18,origWgs:[35.479,117.635],centerDisp:[35.479,117.635],hintSource:'',dragging:false,lastX:0,lastY:0};
  function ll2px(lat,lng,z){const n=256*Math.pow(2,z);const x=(lng+180)/360*n;const r=lat*Math.PI/180;const y=(1-Math.log(Math.tan(r)+1/Math.cos(r))/Math.PI)/2*n;return[x,y];}
  function px2ll(x,y,z){const n=256*Math.pow(2,z);const lng=x/n*360-180;const t=Math.PI-2*Math.PI*y/n;const lat=180/Math.PI*Math.atan(0.5*(Math.exp(t)-Math.exp(-t)));return[lat,lng];}
  function openSmartPinTuner(ctx){
    if(window.TSBridge&&window.TSBridge.available()){
      window.TSBridge.call('location.getMapCenterHint',{}).then(h=>{
        if(h&&h.found&&Math.abs(Number(h.lat||0))>0.0001){
          openPinTuner(Object.assign({},ctx,{lat:Number(h.lat),lng:Number(h.lng),hintSource:String(h.source||'network_hint')}));
        }else{
          openPinTuner(Object.assign({},ctx,{lat:35.479,lng:117.635,hintSource:'fallback_none'}));
          toast('暂未获取到本机位置，请点「重新卫星定位」或拖动地图');
        }
      }).catch(()=>{
        openPinTuner(Object.assign({},ctx,{lat:35.479,lng:117.635,hintSource:'fallback_none'}));
      });
      return;
    }
    openPinTuner(Object.assign({},ctx,{lat:35.479,lng:117.635,hintSource:'fallback_none'}));
  }
  function openPinTuner(ctx){
    pinState.ctx=ctx||{targetMode:'detail'};
    const wLat=Number(ctx.lat),wLng=Number(ctx.lng);
    const valid=!isNaN(wLat)&&!isNaN(wLng)&&(Math.abs(wLat)>0.0001||Math.abs(wLng)>0.0001);
    const initLat=valid?wLat:35.479,initLng=valid?wLng:117.635;
    pinState.origWgs=[initLat,initLng];
    pinState.hintSource=ctx.hintSource||'saved';
    pinState.zoom=(pinState.hintSource==='network_hint'||pinState.hintSource==='db_hint'||pinState.hintSource==='fallback_none')?17:18;
    pinState.centerDisp=pinState.layer==='esri_sat'?[initLat,initLng]:wgs2gcj(initLat,initLng);
    document.querySelectorAll('[data-pin-layer]').forEach(b=>b.classList.toggle('active',b.dataset.pinLayer===pinState.layer));
    $('pin-tuner-modal').classList.remove('hidden');
    requestAnimationFrame(()=>renderPinTiles());
  }
  function pinCurrentWgs(){
    return pinState.layer==='esri_sat'?pinState.centerDisp.slice():gcj2wgs(pinState.centerDisp[0],pinState.centerDisp[1]);
  }
  function renderPinTiles(){
    const vp=$('pin-map-viewport'),tl=$('pin-tile-layer');
    if(!vp||!tl)return;
    const vw=vp.clientWidth||360,vh=vp.clientHeight||420;
    const z=pinState.zoom;
    const tz=Math.min(18,z);
    const overScale=Math.pow(2,z-tz);
    const tileDraw=256*overScale;
    const cpx=ll2px(pinState.centerDisp[0],pinState.centerDisp[1],tz);
    const minX=Math.floor((cpx[0]-vw/2/overScale)/256);
    const maxX=Math.floor((cpx[0]+vw/2/overScale)/256);
    const minY=Math.floor((cpx[1]-vh/2/overScale)/256);
    const maxY=Math.floor((cpx[1]+vh/2/overScale)/256);
    const maxIdx=Math.pow(2,tz)-1;
    let html='';
    for(let x=minX;x<=maxX;x++){
      if(x<0||x>maxIdx)continue;
      for(let y=minY;y<=maxY;y++){
        if(y<0||y>maxIdx)continue;
        const left=Math.round((x*256-cpx[0])*overScale+vw/2);
        const top=Math.round((y*256-cpx[1])*overScale+vh/2);
        const sz=Math.ceil(tileDraw)+1;
        html+='<img src="https://tongshi.local/map-tile?layer='+pinState.layer+'&z='+tz+'&x='+x+'&y='+y+'" style="left:'+left+'px;top:'+top+'px;width:'+sz+'px;height:'+sz+'px" alt="">';
        if(pinState.layer==='amap_sat'||pinState.layer==='qq_sat'){
          html+='<img src="https://tongshi.local/map-tile?layer=amap_ov&z='+tz+'&x='+x+'&y='+y+'" style="left:'+left+'px;top:'+top+'px;width:'+sz+'px;height:'+sz+'px" alt="">';
        }
      }
    }
    tl.innerHTML=html;
    if($('pin-zoom-txt'))$('pin-zoom-txt').textContent=String(z);
    const mpp=156543.03392*Math.cos(pinState.centerDisp[0]*Math.PI/180)/Math.pow(2,z);
    const barM=Math.max(1,Math.round(mpp*64));
    if($('pin-scale-bar'))$('pin-scale-bar').textContent=barM+' 米';
    const wgs=pinCurrentWgs();
    if($('pin-coord-txt'))$('pin-coord-txt').textContent=wgs[0].toFixed(6)+', '+wgs[1].toFixed(6)+' (WGS-84)';
    const d=havM(pinState.origWgs[0],pinState.origWgs[1],wgs[0],wgs[1]);
    if($('pin-offset-txt')){
      if(d>=0.5){
        $('pin-offset-txt').textContent='已微调偏移 '+d.toFixed(1)+' 米（保存后将锁定为人工校准 ±1m）';
      }else if(pinState.hintSource==='network_hint'){
        $('pin-offset-txt').textContent='当前为本机室内参考视角，请拖动对准表箱或室外点「重新卫星定位」';
      }else if(pinState.hintSource==='last_gps'){
        $('pin-offset-txt').textContent='当前为上次卫星位置参考视角，请拖动对准表箱墙角 / 电杆';
      }else if(pinState.hintSource==='db_hint'){
        $('pin-offset-txt').textContent='当前为本地台账参考视角，请拖动对准表箱或点「重新卫星定位」';
      }else if(pinState.hintSource==='fallback_none'){
        $('pin-offset-txt').textContent='暂未取得本机定位，请先点「重新卫星定位」或拖动到目标位置';
      }else{
        $('pin-offset-txt').textContent='拖动地图，将十字准星对准表箱精确墙角 / 电杆';
      }
    }
  }
  (function bindPinEvents(){
    const vp=$('pin-map-viewport');if(!vp)return;
    const onDown=(cx,cy)=>{pinState.dragging=true;pinState.lastX=cx;pinState.lastY=cy;};
    const onMove=(cx,cy)=>{
      if(!pinState.dragging)return;
      const dx=cx-pinState.lastX,dy=cy-pinState.lastY;
      pinState.lastX=cx;pinState.lastY=cy;
      const cpx=ll2px(pinState.centerDisp[0],pinState.centerDisp[1],pinState.zoom);
      pinState.centerDisp=px2ll(cpx[0]-dx,cpx[1]-dy,pinState.zoom);
      renderPinTiles();
    };
    const onUp=()=>{pinState.dragging=false;};
    vp.addEventListener('pointerdown',e=>{vp.setPointerCapture&&vp.setPointerCapture(e.pointerId);onDown(e.clientX,e.clientY);});
    vp.addEventListener('pointermove',e=>onMove(e.clientX,e.clientY));
    vp.addEventListener('pointerup',onUp);vp.addEventListener('pointercancel',onUp);
    document.querySelectorAll('[data-pin-layer]').forEach(btn=>btn.onclick=()=>{
      const curWgs=pinCurrentWgs();
      pinState.layer=btn.dataset.pinLayer;
      pinState.centerDisp=pinState.layer==='esri_sat'?curWgs:wgs2gcj(curWgs[0],curWgs[1]);
      document.querySelectorAll('[data-pin-layer]').forEach(b=>b.classList.toggle('active',b===btn));
      renderPinTiles();
    });
    if($('pin-zoom-in'))$('pin-zoom-in').onclick=()=>{if(pinState.zoom<20){pinState.zoom++;renderPinTiles();}};
    if($('pin-zoom-out'))$('pin-zoom-out').onclick=()=>{if(pinState.zoom>15){pinState.zoom--;renderPinTiles();}};
    if($('pin-close-btn'))$('pin-close-btn').onclick=()=>$('pin-tuner-modal').classList.add('hidden');
    if($('pin-reloc-btn'))$('pin-reloc-btn').onclick=()=>{
      if(window.TSBridge&&window.TSBridge.available()){
        toast('正在定位到当前位置…');
        window.TSBridge.call('location.fastLocate',{targetMode:'pin'}).catch(()=>{});
      }
    };
    if($('pin-save-btn'))$('pin-save-btn').onclick=()=>{
      const wgs=pinCurrentWgs();
      const ctx=pinState.ctx||{targetMode:'detail'};
      $('pin-tuner-modal').classList.add('hidden');
      if(ctx.targetMode==='survey'&&svBox){
        silentUpgradingKey='';
        if(window.TSBridge&&window.TSBridge.available())window.TSBridge.call('location.cancelConverge',{}).catch(()=>{});
        saveSurveyBoxPatch({lat:wgs[0],lng:wgs[1],accuracy:1.0,locSource:'manual',locLabel:''});
        toast('已锁定表箱精确坐标（🎯 ±1m）',{type:'success'});
        return;
      }
      silentUpgradingKey='';
      if(!window.TSBridge||!window.TSBridge.available())return;
      window.TSBridge.call('location.saveManualPin',{
        boxAsset:ctx.boxAsset||'',account:ctx.account||'',asset:ctx.asset||'',
        wgsLat:wgs[0],wgsLng:wgs[1],label:ctx.label||'',linkSameBox:true
      }).then(saved=>{
        if(currentDetail){currentDetail.boxLocation=saved;renderDetail(currentDetail);}
        toast('已锁定人工校准落点（🎯 ±1m，换表不丢）',{type:'success'});
        scheduleAutoWebDavSync();
      }).catch(e=>toast(e.message||'保存失败',{type:'error'}));
    };
  })();

  /* --- v4.5.0 Fast-Hybrid Stage 1 + Silent Background GNSS Stage 2 (top-level scope!) --- */
  let silentUpgradingKey='';
  function triggerFastLocate(ctx){
    if(!window.TSBridge||!window.TSBridge.available()){toast('请在安卓 App 内使用定位功能');return;}
    if(ctx.targetMode==='detail'){
      silentUpgradingKey='detail:'+String(ctx.account||ctx.boxAsset||ctx.asset||'');
    }else if(ctx.targetMode==='survey'&&ctx.boxId){
      silentUpgradingKey='survey:'+String(ctx.boxId);
    }
    toast('正在获取位置…');
    window.TSBridge.call('location.fastLocate',ctx).catch(e=>{
      silentUpgradingKey='';
      toast(e.message||'定位失败，请检查定位权限',{type:'error'});
    });
  }
  function triggerSurveyAutoLocate(boxId){
    if(!window.TSBridge||!window.TSBridge.available())return;
    if(!svBox||String(svBox.id)!==String(boxId)||svBox.hasGps||svBox.locSource==='manual')return;
    const key='survey:'+String(boxId);
    if(silentUpgradingKey===key)return;
    silentUpgradingKey=key;
    window.TSBridge.call('location.fastLocate',{targetMode:'survey',boxId:String(boxId),silent:true}).catch(()=>{
      if(silentUpgradingKey===key)silentUpgradingKey='';
    });
  }
  function handleFastLocSavedEvent(err,data){
    if(err){
      silentUpgradingKey='';
      toast(String(err),{type:'error'});
      return;
    }
    if(!data)return;
    const acc=Math.round(Number(data.accuracy||(data.location&&data.location.accuracy)||0));
    const src=String(data.locSource||(data.location&&data.location.source)||'');
    const upg=!!data.upgrading;
    if(data.targetMode==='survey'&&svBox&&String(svBox.id)===String(data.boxId||'')){
      if(svBox.locSource==='manual'){silentUpgradingKey='';return;}
      if(!upg)silentUpgradingKey='';
      saveSurveyBoxPatch({lat:Number(data.lat),lng:Number(data.lng),accuracy:Number(data.accuracy||30),locSource:src||'network',locLabel:''});
      if(!data.silent){
        toast(src==='gnss'
          ?('🛰 卫星精定完成（±'+acc+'m）'+(upg?' · 后台继续收敛中':''))
          :('📶 已快速定位（±'+acc+'m）'+(upg?' · 后台静默搜星升精中':'')),{type:'success'});
      }
      return;
    }
    if(data.targetMode==='detail'){
      if(!data.saved){
        silentUpgradingKey='';
        const rsn=data.reason==='manual_protected'?'当前已手工校准 (±1m)，未用粗定位覆盖':'当前已有更高精度卫星定位，未降级覆盖';
        toast(rsn);
        return;
      }
      if(!upg)silentUpgradingKey='';
      if(data.location&&currentDetail){
        currentDetail.boxLocation=data.location;
        renderDetail(currentDetail);
      }
      toast(src==='gnss'
        ?('🛰 卫星精定已保存（±'+acc+'m）'+(upg?' · 后台继续优化':''))
        :('📶 已快速定位（±'+acc+'m）'+(upg?' · 后台静默搜星升精中':'')),{type:'success'});
      scheduleAutoWebDavSync();
    }
  }
  function handleSilentGpsUpgradedEvent(data){
    if(!data)return;
    const acc=Number(data.accuracy||(data.location&&data.location.accuracy)||0);
    if(data.targetMode==='survey'&&svBox&&String(svBox.id)===String(data.boxId||'')){
      if(svBox.locSource==='manual')return;
      const oldA=Math.round(Number(svBox.accuracy||0));
      saveSurveyBoxPatch({lat:Number(data.lat),lng:Number(data.lng),accuracy:acc,locSource:'gnss',locLabel:''});
      if(!oldA||acc<=oldA-2){
        toast('🛰 坐标已静默升精：'+(oldA>0?'±'+oldA+'m → ':'')+'±'+acc.toFixed(1)+'m',{type:'success'});
      }
      return;
    }
    if(data.targetMode==='detail'&&data.upgraded&&data.location){
      const oldA=Math.round(Number(data.oldAccuracy||0));
      if(currentDetail){
        currentDetail.boxLocation=data.location;
        renderDetail(currentDetail);
      }
      toast('🛰 已静默升精：'+(oldA>0?'±'+oldA+'m → ':'')+'±'+acc.toFixed(1)+'m',{type:'success'});
      scheduleAutoWebDavSync();
      return;
    }
    if(data.targetMode==='pin'&&$('pin-tuner-modal')&&!$('pin-tuner-modal').classList.contains('hidden')){
      const d=havM(pinState.origWgs[0],pinState.origWgs[1],pinCurrentWgs()[0],pinCurrentWgs()[1]);
      if(d<0.5){
        pinState.origWgs=[Number(data.lat),Number(data.lng)];
        pinState.hintSource='warm_gps';
        pinState.centerDisp=pinState.layer==='esri_sat'?[Number(data.lat),Number(data.lng)]:wgs2gcj(Number(data.lat),Number(data.lng));
        renderPinTiles();
      }
    }
  }
  function handleSilentGpsEndedEvent(data){
    if(!data)return;
    const key=data.targetMode==='survey'?('survey:'+String(data.boxId||'')):(data.targetMode==='detail'?silentUpgradingKey:'');
    if(key&&silentUpgradingKey===key){
      silentUpgradingKey='';
      if(data.targetMode==='detail'&&currentDetail)renderDetail(currentDetail);
      if(data.targetMode==='survey'&&svBox){
        const gt=$('survey-screen-box')&&$('survey-screen-box').querySelector('.sv-gps-txt');
        if(gt){
          if(svBox.hasGps)gt.textContent=gt.textContent.replace('·升精中…','');
          else gt.textContent='尚未记录位置';
        }
      }
    }
  }

  /* --- v4.6.0 One-Trip Zero-Typing Box Survey ("新台区表箱建档") --- */
  const DEFAULT_SV_SPECS=[
    {label:'1位(1×1)',t:1,r:1,c:1},
    {label:'2位(1×2)',t:2,r:1,c:2},
    {label:'4位(2×2)',t:4,r:2,c:2},
    {label:'6位(3×2)',t:6,r:3,c:2},
    {label:'6位(2×3)',t:6,r:2,c:3},
    {label:'8位(2×4)',t:8,r:2,c:4},
    {label:'9位(3×3)',t:9,r:3,c:3},
    {label:'12位(3×4)',t:12,r:3,c:4},
    {label:'三相1位',t:1,r:1,c:1},
    {label:'三相2位',t:2,r:1,c:2},
    {label:'三相4位',t:4,r:2,c:2}
  ];
  const SV_BOX_ACCESS_TAGS=['路边好找','需带梯子','院内/需开门','锁坏/难开','高挂箱','墙角/巷内'];
  const SV_BOX_HAZARD_TAGS=['⚠ 门坏/无锁','⚠ 进线老化','⚠ 表箱锈蚀','⚠ 表位满需扩容','⚠ 光伏接入','⚠ 充电桩接入'];
  const SV_SLOT_STATUS_OPTS=[
    {id:'replace',label:'🔧 待换表',short:'待换',hazard:true},
    {id:'issue',label:'⚠ 异常/黑屏',short:'异常',hazard:true},
    {id:'fault',label:'🔥 严重故障',short:'故障',hazard:true},
    {id:'pv',label:'☀ 光伏表',short:'光伏',cls:'pv'},
    {id:'ev',label:'🔌 充电桩',short:'充电桩',cls:'ev'},
    {id:'vacant_home',label:'🏚 空房/停电',short:'空房'}
  ];
  function getSurveySpecs(){
    if(Array.isArray(state.surveySpecs)&&state.surveySpecs.length){
      const clean=state.surveySpecs.filter(s=>s&&s.label&&Number(s.r)>=1&&Number(s.c)>=1).map(s=>({
        label:String(s.label).trim(),t:Math.max(1,Number(s.t||s.r*s.c)),r:Math.max(1,Math.min(12,Number(s.r))),c:Math.max(1,Math.min(8,Number(s.c)))
      }));
      if(clean.length)return clean;
    }
    return DEFAULT_SV_SPECS.map(s=>Object.assign({},s));
  }
  function saveSurveySpecs(next){
    state.surveySpecs=next;
    save();
  }
  function getSurveyBoxTagPool(){
    if(Array.isArray(state.surveyBoxTags)&&state.surveyBoxTags.length){
      const clean=state.surveyBoxTags.map(x=>String(x||'').trim()).filter(Boolean);
      if(clean.length)return clean;
    }
    return SV_BOX_ACCESS_TAGS.concat(SV_BOX_HAZARD_TAGS);
  }
  function saveSurveyBoxTagPool(next){
    state.surveyBoxTags=next;
    save();
  }
  function getSurveySlotTagPool(){
    if(Array.isArray(state.surveySlotTags)&&state.surveySlotTags.length){
      const clean=state.surveySlotTags.filter(o=>o&&o.id&&o.label);
      if(clean.length)return clean;
    }
    return SV_SLOT_STATUS_OPTS.map(o=>Object.assign({},o));
  }
  function saveSurveySlotTagPool(next){
    state.surveySlotTags=next;
    save();
  }
  function rememberLastSurveySpec(sp){
    if(!sp||!sp.label)return;
    state.lastSurveySpec={label:sp.label,t:Number(sp.t||sp.totalSlots||6),r:Number(sp.r||sp.gridRows||3),c:Number(sp.c||sp.gridCols||2)};
    save();
  }
  function slotCode(s){return s?(s.rowNo+'-'+s.colNo):'';}
  function isSurveyHazardTag(t){
    const s=String(t||'');
    return s.indexOf('⚠')>=0||s.indexOf('坏')>=0||s.indexOf('老化')>=0||s.indexOf('锈')>=0||s.indexOf('扩容')>=0||s.indexOf('破')>=0||s.indexOf('无锁')>=0;
  }
  let svScreen='projects',svProjects=[],svTrashed=[],svTrashedBoxes=[],svProject=null,svBox=null,svFilter='all',svSwapMode=false,svSwapA=0,svEditingSlot=null,svEditingSlotStatus='',svSpecsEditing=false,svSpecsExpanded=false,svNotesExpanded=false,svTagsEditing=false,svSlotTagsEditing=false,svShowStreetChain=false,svSuggestedArea='',svMissingCache=null,svAreaListCache=[],svMeterCheckPrefix='';
  function refreshSurveyPrefixInfo(){
    if(window.TSBridge&&window.TSBridge.available()){
      window.TSBridge.call('survey.getPrefixInfo',{}).then(r=>{if(r&&typeof r.prefix==='string')svMeterCheckPrefix=r.prefix.trim();}).catch(()=>{});
    }
  }
  function closeSurveyMoreMenu(){
    if($('survey-more-menu'))$('survey-more-menu').classList.add('hidden');
    if($('survey-more-btn'))$('survey-more-btn').setAttribute('aria-expanded','false');
  }
  function openSurveyView(){
    closeSurveyMoreMenu();
    ['query','history','data','sponsor','settings'].forEach(t=>{if($('view-'+t))$('view-'+t).classList.add('hidden');});
    if($('view-survey'))$('view-survey').classList.remove('hidden');
    refreshSurveyPrefixInfo();
    loadSurveyProjects();
  }
  function handleSurveyBack(){
    closeSurveyMoreMenu();
    if(svScreen==='box'){svScreen='project';svBox=null;svSwapMode=false;svSwapA=0;svShowStreetChain=false;loadSurveyProject(svProject.id);return;}
    if(svScreen==='project'){svScreen='projects';svProject=null;svSuggestedArea='';loadSurveyProjects();return;}
    switchTab('sponsor');
  }
  if($('survey-back-btn'))$('survey-back-btn').onclick=()=>handleSurveyBack();
  if($('survey-head-action'))$('survey-head-action').onclick=()=>{
    closeSurveyMoreMenu();
    if(svScreen==='projects')promptNewSurveyProject();
    else if(svScreen==='project')createNewSurveyBox();
  };
  function promptStrongDelete(title,summary,actionBtn,hasData,onProceed){
    if(!hasData){
      openConfirmDialog(title,summary,actionBtn,onProceed);
      return;
    }
    openInputModal({
      title:title,
      desc:summary+'（防误删保护：请手动输入“删除”两个字确认）',
      placeholder:'请输入 删除',
      value:''
    },val=>{
      if(String(val||'').trim()!=='删除'){
        toast('未输入“删除”，已安全取消操作');
        return;
      }
      onProceed();
    });
  }
  if($('survey-head-scanbox'))$('survey-head-scanbox').onclick=()=>{
    closeSurveyMoreMenu();
    if(svScreen==='box'&&svBox)native('scanForSurvey',[false,JSON.stringify({action:'boxNo'})]);
  };
  function openSurveyMoreMenu(){
    const menu=$('survey-more-menu'),btn=$('survey-more-btn');
    if(!menu||!btn)return;
    const isOpen=!menu.classList.contains('hidden');
    if(isOpen){closeSurveyMoreMenu();return;}
    const prefTag=svMeterCheckPrefix?('（'+esc(svMeterCheckPrefix)+'）'):'（未设前缀）';
    const prefItem='<button type="button" data-svm="toggle-prefix">'+icon('shield')+'<span>严格前缀校验：'+(state.surveyStrictPrefix?'已开启':'已关闭')+'</span><small>'+prefTag+'</small></button>';
    if(svScreen==='project'&&svProject){
      menu.innerHTML='<button type="button" data-svm="rename">'+icon('edit')+'<span>重命名台区</span></button>'
        +'<button type="button" data-svm="bind-area">'+icon('link')+'<span>关联主库台区（查漏扫）</span></button>'
        +prefItem
        +'<button type="button" data-svm="backup">'+icon('download')+'<span>导出备份 CSV</span></button>'
        +'<div class="menu-divider"></div>'
        +'<button type="button" class="menu-danger" data-svm="trash-proj">'+icon('trash')+'<span>移入回收站（30天可还原）</span></button>';
    }else if(svScreen==='box'&&svBox){
      menu.innerHTML=prefItem
        +'<button type="button" data-svm="clear-slots">'+icon('close')+'<span>清空本箱已扫表位</span></button>'
        +'<div class="menu-divider"></div>'
        +'<button type="button" class="menu-danger" data-svm="del-box">'+icon('trash')+'<span>删除此表箱（进回收站）</span></button>';
    }else{
      return;
    }
    menu.classList.remove('hidden');
    btn.setAttribute('aria-expanded','true');
    menu.querySelectorAll('[data-svm]').forEach(item=>item.onclick=()=>{
      const act=item.dataset.svm;
      closeSurveyMoreMenu();
      if(act==='rename'&&svProject){
        openInputModal({title:'重命名台区采集本',desc:'修改台区显示名称',placeholder:'台区名称',value:svProject.name||''},val=>{
          const name=String(val||'').trim();if(!name)return;
          window.TSBridge.call('survey.saveProject',{id:svProject.id,name,areaName:name}).then(proj=>{
            svProject=proj;renderSurveyProject();toast('已重命名台区',{type:'success'});
          }).catch(e=>toast(e.message||'修改失败',{type:'error'}));
        });
      }else if(act==='toggle-prefix'){
        state.surveyStrictPrefix=!state.surveyStrictPrefix;
        save();
        refreshSurveyPrefixInfo();
        if(state.surveyStrictPrefix){
          toast(svMeterCheckPrefix?('已开启严格前缀校验：仅允许「'+svMeterCheckPrefix+'」开头电表'):'已开启严格前缀校验（请先在「台区核表」中设置资产号前缀）',{type:'success'});
        }else{
          toast('已关闭严格前缀校验（恢复仅拦截明显乱码）');
        }
      }else if(act==='bind-area'&&svProject){
        openSurveyAreaPickModal();
      }else if(act==='backup'&&svProject){
        window.TSBridge.call('survey.exportCsv',{projectId:svProject.id,action:'save'}).catch(e=>toast(e.message||'导出失败',{type:'error'}));
      }else if(act==='trash-proj'&&svProject){
        openConfirmDialog(
          '确认移入 30 天回收站？',
          '「'+esc(svProject.name)+'」包含 '+svProject.totalBoxes+' 个表箱、'+svProject.installedMeters+' 块电表。<br><br>移入后 30 天内可在建档首页「回收站」一键还原。',
          '移入回收站',
          ()=>window.TSBridge.call('survey.trashProject',{id:svProject.id}).then(()=>{
            toast('已移入回收站（30天内可随时还原）');
            svProject=null;loadSurveyProjects();
          }).catch(e=>toast(e.message||'操作失败',{type:'error'}))
        );
      }else if(act==='clear-slots'&&svBox){
        openConfirmDialog(
          '确认清空本箱已扫表位？',
          '将清空「'+esc(svBox.boxNo)+'」内已录的 '+svBox.installedCount+' 块电表（保留表箱规格、GPS坐标与照片）。',
          '确认清空',
          ()=>window.TSBridge.call('survey.clearBoxSlots',{id:svBox.id}).then(bx=>{
            svBox=bx;renderSurveyBox();toast('已清空表位');
          }).catch(e=>toast(e.message||'清空失败',{type:'error'}))
        );
      }else if(act==='del-box'&&svBox){
        openConfirmDialog(
          '确认删除此表箱？',
          '将把「'+esc(svBox.boxNo)+'」（含 '+svBox.installedCount+' 块电表、定位与双图）移入 30 天回收站，误删可随时在建档首页「回收站」一键还原。',
          '确认删除',
          ()=>window.TSBridge.call('survey.trashBox',{id:svBox.id}).then(()=>{
            toast('表箱已移入回收站（30天内可还原）');svScreen='project';svBox=null;svShowStreetChain=false;loadSurveyProject(svProject.id);
          }).catch(e=>toast(e.message||'删除失败',{type:'error'}))
        );
      }
    });
  }
  if($('survey-more-btn'))$('survey-more-btn').onclick=e=>{e.stopPropagation();openSurveyMoreMenu();};
  document.addEventListener('click',e=>{
    const m=$('survey-more-menu'),b=$('survey-more-btn');
    if(m&&!m.classList.contains('hidden')&&!m.contains(e.target)&&(!b||!b.contains(e.target)))closeSurveyMoreMenu();
  });
  function renderSurveyStickyBar(){
    const bar=$('survey-sticky-next'),chainBar=$('survey-chain-float');
    if(!bar)return;
    if(svScreen!=='box'||!svBox){
      bar.classList.add('hidden');
      if(chainBar)chainBar.classList.add('hidden');
      return;
    }
    if(chainBar){
      if(svShowStreetChain&&svBox.hasPhoto&&!svBox.hasStreetPhoto){
        chainBar.classList.remove('hidden');
        chainBar.innerHTML='<span>表箱近景照已存，顺手拍张街道远景照？</span><span style="display:flex;align-items:center;gap:4px"><button type="button" id="sv-chain-street-btn" class="sv-chain-go">拍街道照 ›</button><button type="button" id="sv-chain-dismiss" class="sv-chain-x" aria-label="忽略">×</button></span>';
        if($('sv-chain-street-btn'))$('sv-chain-street-btn').onclick=()=>{svShowStreetChain=false;renderSurveyStickyBar();native('captureBoxPhoto',['survey:'+svBox.id+':street',true]);};
        if($('sv-chain-dismiss'))$('sv-chain-dismiss').onclick=()=>{svShowStreetChain=false;renderSurveyStickyBar();};
      }else{
        chainBar.classList.add('hidden');
      }
    }
    bar.classList.remove('hidden');
    const okGps=!!svBox.hasGps,okNear=!!svBox.hasPhoto,okStreet=!!svBox.hasStreetPhoto;
    bar.innerHTML='<div class="sv-sticky-checks">'
      +'<span class="sv-chk'+(okGps?' ok':'')+'">'+(okGps?'✓':'○')+' 定位</span>'
      +'<span class="sv-chk'+(okNear?' ok':'')+'">'+(okNear?'✓':'○')+' 近照</span>'
      +'<span class="sv-chk'+(okStreet?' ok':'')+'">'+(okStreet?'✓':'○')+' 远景</span>'
      +'</div>'
      +'<div class="sv-sticky-btns">'
      +'<button type="button" id="sv-batch-scan" class="sv-scan-btn">连扫电表</button>'
      +'<button type="button" id="sv-btn-done-next" class="sv-next-btn">下一箱 ›</button>'
      +'</div>';
    if($('sv-batch-scan'))$('sv-batch-scan').onclick=()=>native('scanForSurvey',[true,JSON.stringify({action:'meters',targetSlotIndex:0})]);
    if($('sv-btn-done-next'))$('sv-btn-done-next').onclick=()=>onSurveyFinishAndNext();
  }
  function onSurveyFinishAndNext(){
    if(!svBox)return;
    const missing=[];
    if(!svBox.hasGps)missing.push({key:'gps',txt:'尚未记录表箱 GPS 定位',btn:'马上定位'});
    if(!svBox.hasPhoto)missing.push({key:'near',txt:'尚未拍「表箱近景照」',btn:'拍表箱照'});
    if(!svBox.hasStreetPhoto)missing.push({key:'street',txt:'尚未拍「街道远景照」',btn:'拍街道照'});
    if(Number(svBox.installedCount||0)===0)missing.push({key:'meters',txt:'箱内还没有录电表',btn:'去连扫'});
    if(!missing.length){
      toast('本箱资料齐全，已开启下一箱',{type:'success'});
      createNewSurveyBox();
      return;
    }
    const list=$('sv-leave-items');
    if(list){
      list.innerHTML=missing.map(m=>'<div class="sv-leave-row"><span>'+m.txt+'</span><button type="button" class="sv-leave-fix" data-sv-fix="'+m.key+'">'+m.btn+'</button></div>').join('');
      list.querySelectorAll('[data-sv-fix]').forEach(btn=>btn.onclick=()=>{
        const k=btn.dataset.svFix;
        $('sv-leave-modal').classList.add('hidden');
        if(k==='gps')triggerFastLocate({targetMode:'survey',boxId:svBox.id});
        else if(k==='near')native('captureBoxPhoto',['survey:'+svBox.id,true]);
        else if(k==='street')native('captureBoxPhoto',['survey:'+svBox.id+':street',true]);
        else if(k==='meters')native('scanForSurvey',[true,JSON.stringify({action:'meters',targetSlotIndex:0})]);
      });
    }
    $('sv-leave-modal').classList.remove('hidden');
  }
  if($('sv-leave-stay'))$('sv-leave-stay').onclick=()=>$('sv-leave-modal').classList.add('hidden');
  if($('sv-leave-skip'))$('sv-leave-skip').onclick=()=>{$('sv-leave-modal').classList.add('hidden');createNewSurveyBox();};
  if($('sv-leave-modal'))$('sv-leave-modal').addEventListener('click',e=>{if(e.target===$('sv-leave-modal'))$('sv-leave-modal').classList.add('hidden');});

  function syncSurveyHeader(){
    const t=$('survey-title'),sub=$('survey-subtitle'),act=$('survey-head-action'),scanBoxBtn=$('survey-head-scanbox'),moreBtn=$('survey-more-btn');
    closeSurveyMoreMenu();
    if(svScreen==='projects'){
      t.textContent='新台区表箱建档';sub.textContent='自动定位 · 零打字标隐患 · 查漏扫协作';
      if(act){act.textContent='+ 新建台区';act.classList.remove('hidden');}
      if(scanBoxBtn)scanBoxBtn.classList.add('hidden');
      if(moreBtn)moreBtn.classList.add('hidden');
      $('survey-screen-projects').classList.remove('hidden');$('survey-screen-project').classList.add('hidden');$('survey-screen-box').classList.add('hidden');
    }else if(svScreen==='project'&&svProject){
      t.textContent=svProject.name;sub.textContent='共 '+svProject.totalBoxes+' 个表箱 · 剩余 '+svProject.vacantSlots+' 个空表位';
      if(act){act.textContent='+ 新建表箱';act.classList.remove('hidden');}
      if(scanBoxBtn)scanBoxBtn.classList.add('hidden');
      if(moreBtn)moreBtn.classList.remove('hidden');
      $('survey-screen-projects').classList.add('hidden');$('survey-screen-project').classList.remove('hidden');$('survey-screen-box').classList.add('hidden');
    }else if(svScreen==='box'&&svBox){
      t.textContent=svBox.boxNo;sub.textContent=svBox.specLabel+(svProject&&svProject.name?' · '+svProject.name:'');
      if(act)act.classList.add('hidden');
      if(scanBoxBtn)scanBoxBtn.classList.remove('hidden');
      if(moreBtn)moreBtn.classList.remove('hidden');
      $('survey-screen-projects').classList.add('hidden');$('survey-screen-project').classList.add('hidden');$('survey-screen-box').classList.remove('hidden');
    }
    renderSurveyStickyBar();
  }
  function openSurveyTrashModal(){
    renderSurveyTrashModal();
    if($('sv-trash-modal'))$('sv-trash-modal').classList.remove('hidden');
  }
  function renderSurveyTrashModal(){
    const list=$('sv-trash-list'),emptyBtn=$('sv-trash-empty-btn');
    if(!list)return;
    const totalCount=svTrashed.length+svTrashedBoxes.length;
    if(emptyBtn)emptyBtn.disabled=(totalCount===0);
    if(!totalCount){
      list.innerHTML='<div style="padding:20px 10px;text-align:center;opacity:.7;font-size:12.5px">回收站目前是空的<br><span style="font-size:11px">删除的台区或表箱都会暂存于此，保留 30 天</span></div>';
      return;
    }
    const projHtml=svTrashed.map(tp=>'<div class="sv-trash-item">'
      +'<div style="min-width:0;flex:1"><div><span class="sv-trash-tag">台区</span><strong>'+esc(tp.name)+'</strong></div>'
      +'<div style="opacity:.72;margin-top:3px">'+tp.boxCount+' 箱 · '+tp.meterCount+' 块表 · 剩 '+tp.daysLeft+' 天过期</div></div>'
      +'<div class="sv-trash-actions"><button type="button" class="sv-trash-restore" data-sv-restore-p="'+esc(tp.id)+'">一键还原</button><button type="button" class="sv-trash-purge" data-sv-purge-p="'+esc(tp.id)+'">彻底删</button></div>'
      +'</div>').join('');
    const boxHtml=svTrashedBoxes.map(tb=>'<div class="sv-trash-item">'
      +'<div style="min-width:0;flex:1"><div><span class="sv-trash-tag box">表箱</span><strong>'+esc(tb.boxNo)+'</strong> <small style="opacity:.7">'+esc(tb.specLabel||'')+'</small></div>'
      +'<div style="opacity:.72;margin-top:3px">所属：'+esc(tb.projectName)+' · '+tb.meterCount+' 块表 · 剩 '+tb.daysLeft+' 天过期</div></div>'
      +'<div class="sv-trash-actions"><button type="button" class="sv-trash-restore" data-sv-restore-b="'+esc(tb.id)+'">一键还原</button><button type="button" class="sv-trash-purge" data-sv-purge-b="'+esc(tb.id)+'">彻底删</button></div>'
      +'</div>').join('');
    list.innerHTML=projHtml+boxHtml;
    list.querySelectorAll('[data-sv-restore-p]').forEach(btn=>btn.onclick=()=>{
      window.TSBridge.call('survey.restoreProject',{id:btn.dataset.svRestoreP}).then(()=>{
        toast('已成功还原台区采集本',{type:'success'});reloadSurveyTrashAndProjects();
      }).catch(e=>toast(e.message||'还原失败',{type:'error'}));
    });
    list.querySelectorAll('[data-sv-purge-p]').forEach(btn=>btn.onclick=()=>{
      const tp=svTrashed.find(x=>x.id===btn.dataset.svPurgeP);
      openConfirmDialog('彻底删除此台区？','将永久销毁「'+esc(tp?tp.name:'该台区')+'」且无法恢复。','永久删除',()=>{
        window.TSBridge.call('survey.deleteProject',{id:btn.dataset.svPurgeP}).then(()=>{
          toast('已彻底删除');reloadSurveyTrashAndProjects();
        }).catch(e=>toast(e.message||'删除失败',{type:'error'}));
      });
    });
    list.querySelectorAll('[data-sv-restore-b]').forEach(btn=>btn.onclick=()=>{
      window.TSBridge.call('survey.restoreBox',{id:btn.dataset.svRestoreB}).then(()=>{
        toast('已成功还原表箱到原台区',{type:'success'});reloadSurveyTrashAndProjects();
      }).catch(e=>toast(e.message||'还原失败',{type:'error'}));
    });
    list.querySelectorAll('[data-sv-purge-b]').forEach(btn=>btn.onclick=()=>{
      const tb=svTrashedBoxes.find(x=>x.id===btn.dataset.svPurgeB);
      openConfirmDialog('彻底删除此表箱？','将永久销毁「'+esc(tb?tb.boxNo:'该表箱')+'」及内含照片与记录，无法恢复。','永久删除',()=>{
        window.TSBridge.call('survey.deleteBox',{id:btn.dataset.svPurgeB}).then(()=>{
          toast('表箱已彻底删除');reloadSurveyTrashAndProjects();
        }).catch(e=>toast(e.message||'删除失败',{type:'error'}));
      });
    });
  }
  function reloadSurveyTrashAndProjects(){
    Promise.all([
      window.TSBridge.call('survey.listProjects',{}),
      window.TSBridge.call('survey.listTrashedProjects',{}).catch(()=>[]),
      window.TSBridge.call('survey.listTrashedBoxes',{}).catch(()=>[])
    ]).then(([list,trashed,trashedBoxes])=>{
      svProjects=Array.isArray(list)?list:[];
      svTrashed=Array.isArray(trashed)?trashed:[];
      svTrashedBoxes=Array.isArray(trashedBoxes)?trashedBoxes:[];
      renderSurveyProjectsScreen();
      if($('sv-trash-modal')&&!$('sv-trash-modal').classList.contains('hidden'))renderSurveyTrashModal();
    }).catch(e=>toast(e.message||'刷新失败',{type:'error'}));
  }
  if($('sv-trash-close-btn'))$('sv-trash-close-btn').onclick=()=>$('sv-trash-modal').classList.add('hidden');
  if($('sv-trash-modal'))$('sv-trash-modal').addEventListener('click',e=>{if(e.target===$('sv-trash-modal'))$('sv-trash-modal').classList.add('hidden');});
  if($('sv-trash-empty-btn'))$('sv-trash-empty-btn').onclick=()=>{
    const totalCount=svTrashed.length+svTrashedBoxes.length;
    if(!totalCount)return;
    promptStrongDelete(
      '清空全部回收站？',
      '将永久销毁回收站内全部 '+svTrashed.length+' 个台区和 '+svTrashedBoxes.length+' 个表箱（含所有表位与照片），不可恢复。',
      '确认清空',
      true,
      ()=>window.TSBridge.call('survey.emptyTrash',{}).then(()=>{
        toast('已彻底清空回收站');
        reloadSurveyTrashAndProjects();
      }).catch(e=>toast(e.message||'清空失败',{type:'error'}))
    );
  };

  function renderSurveyProjectsScreen(){
    const host=$('survey-screen-projects');if(!host)return;
    let html='';
    if(!svProjects.length){
      html='<div class="sv-card" style="text-align:center;padding:24px 16px"><strong>还没有新接管台区采集本</strong><p style="font-size:12px;opacity:.75;margin:8px 0 14px">支持没有数据库时先去现场扫电表资产号、自动定位拍双图、零打字标隐患；后期一键匹配主库或合并同事建档包！</p><button type="button" id="sv-empty-new" class="setting-action-btn">+ 新建第一个接管台区</button></div>';
    }else{
      html=svProjects.map(p=>'<div class="sv-card" data-sv-pid="'+esc(p.id)+'">'
        +'<div class="sv-card-top"><strong>'+esc(p.name)+'</strong><span class="sv-badge '+(p.vacantCount>0?'vac':'full')+'">'+(p.vacantCount>0?'剩 '+p.vacantCount+' 空位':'已满箱')+'</span></div>'
        +'<p class="sv-card-meta">'+p.boxCount+' 箱 · 已装 '+p.meterCount+'/'+p.totalSlots+' 位'
        +(p.boundArea?' · 已关联 '+esc(p.boundArea):'')
        +(p.unmatchedCount?' · <span class="sv-unmatched-txt">待匹配 '+p.unmatchedCount+'</span>':'')+'</p>'
        +'</div>').join('');
    }
    html+='<button type="button" id="sv-import-bundle-root" class="sv-import-banner">导入同事的建档协作包（.tssurvey.zip）</button>';
    const trashTotal=svTrashed.length+svTrashedBoxes.length;
    html+='<button type="button" id="sv-trash-entry-btn" class="sv-trash-entry">'
      +'<span class="sv-trash-entry-left">'+icon('trash')+'<span><strong>回收站</strong><small>'
      +(trashTotal>0?('包含 '+svTrashed.length+' 个台区、'+svTrashedBoxes.length+' 个表箱 · 30 天内可还原'):'删除的台区与表箱自动保留 30 天')
      +'</small></span></span>'
      +'<span class="sv-trash-count'+(trashTotal>0?' has':'')+'">'+(trashTotal>0?(trashTotal+' 项 ›'):'空 ›')+'</span>'
      +'</button>';
    host.innerHTML=html;
    if($('sv-empty-new'))$('sv-empty-new').onclick=()=>promptNewSurveyProject();
    if($('sv-import-bundle-root'))$('sv-import-bundle-root').onclick=()=>window.TSBridge.call('survey.pickImportBundle',{projectId:''}).catch(e=>toast(e.message||'无法打开文件选择',{type:'error'}));
    if($('sv-trash-entry-btn'))$('sv-trash-entry-btn').onclick=()=>openSurveyTrashModal();
    host.querySelectorAll('[data-sv-pid]').forEach(el=>el.onclick=()=>loadSurveyProject(el.dataset.svPid));
  }
  function loadSurveyProjects(){
    svScreen='projects';syncSurveyHeader();
    if(!window.TSBridge||!window.TSBridge.available()){$('survey-screen-projects').innerHTML='<div class="sv-card">请在安卓 App 内使用新台区表箱建档。</div>';return;}
    Promise.all([
      window.TSBridge.call('survey.listProjects',{}),
      window.TSBridge.call('survey.listTrashedProjects',{}).catch(()=>[]),
      window.TSBridge.call('survey.listTrashedBoxes',{}).catch(()=>[])
    ]).then(([list,trashed,trashedBoxes])=>{
      svProjects=Array.isArray(list)?list:[];
      svTrashed=Array.isArray(trashed)?trashed:[];
      svTrashedBoxes=Array.isArray(trashedBoxes)?trashedBoxes:[];
      renderSurveyProjectsScreen();
    }).catch(e=>toast(e.message||'读取失败',{type:'error'}));
  }
  function promptNewSurveyProject(){
    openInputModal({title:'新建接管台区采集本',desc:'输入台区名称（如：2026新接管-王庄1号变）',placeholder:'台区名称',value:''},val=>{
      const name=String(val||'').trim();if(!name)return;
      window.TSBridge.call('survey.saveProject',{name,areaName:name}).then(proj=>{
        svProject=proj;svScreen='project';renderSurveyProject();toast('已创建台区采集本',{type:'success'});
      }).catch(e=>toast(e.message||'创建失败',{type:'error'}));
    });
  }
  function loadSurveyProject(pid){
    svScreen='project';
    window.TSBridge.call('survey.getProject',{id:pid}).then(proj=>{
      svProject=proj;renderSurveyProject();
    }).catch(e=>toast(e.message||'加载失败',{type:'error'}));
  }
  function openSurveyAreaPickModal(){
    if(!svProject)return;
    $('sv-area-search').value='';
    $('sv-area-list').innerHTML='<div style="padding:12px;text-align:center;opacity:.7;font-size:12px">正在读取主库台区列表…</div>';
    $('sv-area-pick-modal').classList.remove('hidden');
    window.TSBridge.call('survey.listMainDbAreas',{query:''}).then(arr=>{
      svAreaListCache=Array.isArray(arr)?arr:[];
      renderSurveyAreaPickList('');
    }).catch(e=>{
      $('sv-area-list').innerHTML='<div style="padding:12px;text-align:center;opacity:.7;font-size:12px">'+(e.message||'当前主库暂无台区数据')+'</div>';
    });
  }
  function renderSurveyAreaPickList(q){
    const host=$('sv-area-list');if(!host)return;
    const kw=String(q||'').trim().toLowerCase();
    const list=svAreaListCache.filter(a=>!kw||String(a.area||'').toLowerCase().includes(kw)).slice(0,120);
    if(!list.length){host.innerHTML='<div style="padding:14px;text-align:center;opacity:.7;font-size:12px">未找到匹配台区</div>';return;}
    host.innerHTML=list.map(a=>'<button type="button" class="sv-area-row" data-sv-pick-area="'+esc(a.area)+'"><strong>'+esc(a.area)+'</strong><span>'+Number(a.count||0)+' 户</span></button>').join('');
    host.querySelectorAll('[data-sv-pick-area]').forEach(btn=>btn.onclick=()=>{
      const area=btn.dataset.svPickArea;
      window.TSBridge.call('survey.bindArea',{projectId:svProject.id,boundArea:area}).then(proj=>{
        svProject=proj;svSuggestedArea='';$('sv-area-pick-modal').classList.add('hidden');renderSurveyProject();
        toast('已绑定主库台区：'+area,{type:'success'});
      }).catch(e=>toast(e.message||'绑定失败',{type:'error'}));
    });
  }
  if($('sv-area-search'))$('sv-area-search').oninput=()=>renderSurveyAreaPickList($('sv-area-search').value);
  if($('sv-area-cancel'))$('sv-area-cancel').onclick=()=>$('sv-area-pick-modal').classList.add('hidden');
  if($('sv-area-unbind'))$('sv-area-unbind').onclick=()=>{
    if(!svProject)return;
    window.TSBridge.call('survey.bindArea',{projectId:svProject.id,boundArea:''}).then(proj=>{
      svProject=proj;$('sv-area-pick-modal').classList.add('hidden');renderSurveyProject();toast('已取消台区绑定');
    }).catch(e=>toast(e.message||'操作失败',{type:'error'}));
  };
  if($('sv-area-pick-modal'))$('sv-area-pick-modal').addEventListener('click',e=>{if(e.target===$('sv-area-pick-modal'))$('sv-area-pick-modal').classList.add('hidden');});

  function openSurveyMissingModal(){
    if(!svProject||!svProject.boundArea){openSurveyAreaPickModal();return;}
    $('sv-missing-search').value='';
    $('sv-missing-sub').textContent='正在核对「'+svProject.boundArea+'」漏扫户…';
    $('sv-missing-list').innerHTML='<div style="padding:12px;text-align:center;opacity:.7;font-size:12px">核对中…</div>';
    $('sv-missing-modal').classList.remove('hidden');
    window.TSBridge.call('survey.getMissingMeters',{projectId:svProject.id}).then(res=>{
      svMissingCache=res;
      $('sv-missing-sub').textContent='绑定台区：'+res.boundArea+' · 已扫 '+res.scannedCount+'/'+res.dbTotal+' 户 · 漏扫 '+res.missingCount+' 户';
      renderSurveyMissingList('');
    }).catch(e=>{$('sv-missing-list').innerHTML='<div style="padding:12px;text-align:center;opacity:.7;font-size:12px">'+esc(e.message||'查询失败')+'</div>';});
  }
  function renderSurveyMissingList(q){
    const host=$('sv-missing-list');if(!host||!svMissingCache)return;
    const kw=String(q||'').trim().toLowerCase();
    const items=(svMissingCache.items||[]).filter(r=>!kw||(String(r.name||'')+String(r.address||'')+String(r.asset||'')+String(r.account||'')).toLowerCase().includes(kw));
    if(!items.length){
      host.innerHTML='<div style="padding:16px;text-align:center;opacity:.75;font-size:12.5px">'+(svMissingCache.missingCount===0?'🎉 本台区所有用户均已扫完清零！':'没有符合筛选条件的漏扫户')+'</div>';
      return;
    }
    host.innerHTML=items.slice(0,200).map(r=>{
      const tail=String(r.asset||'').slice(-6);
      const sub=[tail?('尾'+tail):'',r.boxAsset?('原箱'+String(r.boxAsset).slice(-6)):'',r.address||''].filter(Boolean).join(' · ');
      return '<div class="sv-missing-item"><div class="sv-missing-item-main"><strong>'+esc(r.name||'未填户名')+' <small style="display:inline;font-weight:500">'+esc(r.account||'')+'</small></strong>'
        +'<small>'+esc(sub||'无地址')+'</small></div>'
        +(r.phone?'<button type="button" class="sv-missing-dial" data-sv-dial="'+esc(r.phone)+'">📞 拨号</button>':'')+'</div>';
    }).join('')+(items.length>200?'<div style="text-align:center;font-size:11px;opacity:.65;padding:6px">仅显示前 200 户，可输入关键字缩小范围</div>':'');
    host.querySelectorAll('[data-sv-dial]').forEach(btn=>btn.onclick=()=>dial(btn.dataset.svDial));
  }
  if($('sv-missing-search'))$('sv-missing-search').oninput=()=>renderSurveyMissingList($('sv-missing-search').value);
  if($('sv-missing-close'))$('sv-missing-close').onclick=()=>$('sv-missing-modal').classList.add('hidden');
  if($('sv-missing-rebind'))$('sv-missing-rebind').onclick=()=>{$('sv-missing-modal').classList.add('hidden');openSurveyAreaPickModal();};
  if($('sv-missing-modal'))$('sv-missing-modal').addEventListener('click',e=>{if(e.target===$('sv-missing-modal'))$('sv-missing-modal').classList.add('hidden');});

  if($('sv-collab-close'))$('sv-collab-close').onclick=()=>$('sv-collab-modal').classList.add('hidden');
  if($('sv-collab-modal'))$('sv-collab-modal').addEventListener('click',e=>{if(e.target===$('sv-collab-modal'))$('sv-collab-modal').classList.add('hidden');});
  if($('sv-collab-share'))$('sv-collab-share').onclick=()=>{
    if(!svProject)return;
    $('sv-collab-modal').classList.add('hidden');
    window.TSBridge.call('survey.exportBundle',{projectId:svProject.id,action:'share'}).then(r=>toast('建档协作包已打包（'+r.boxCount+' 箱，'+r.photoCount+' 张图）',{type:'success'})).catch(e=>toast(e.message||'打包失败',{type:'error'}));
  };
  if($('sv-collab-save'))$('sv-collab-save').onclick=()=>{
    if(!svProject)return;
    $('sv-collab-modal').classList.add('hidden');
    window.TSBridge.call('survey.exportBundle',{projectId:svProject.id,action:'save'}).catch(e=>toast(e.message||'保存失败',{type:'error'}));
  };
  if($('sv-collab-merge'))$('sv-collab-merge').onclick=()=>{
    if(!svProject)return;
    $('sv-collab-modal').classList.add('hidden');
    window.TSBridge.call('survey.pickImportBundle',{projectId:svProject.id}).catch(e=>toast(e.message||'无法打开文件选择',{type:'error'}));
  };

  function renderSurveyProject(){
    if(!svProject)return;syncSurveyHeader();
    const boxes=Array.isArray(svProject.boxes)?svProject.boxes:[];
    const filtered=boxes.filter(b=>{
      if(svFilter==='vac')return b.vacantCount>0;
      if(svFilter==='full')return b.vacantCount===0;
      if(svFilter==='inc')return !!b.incomplete;
      if(svFilter==='haz')return !!b.hasHazard;
      if(svFilter==='unm')return b.unmatchedCount>0;
      return true;
    });
    let covHtml='';
    if(svProject.boundArea){
      const tot=Number(svProject.dbAreaTotal||0),sc=Number(svProject.areaScanned||0),ms=Number(svProject.areaMissing||0);
      const pct=tot>0?Math.min(100,Math.round(sc*100/tot)):0;
      covHtml='<div class="sv-cov-card">'
        +'<div class="sv-cov-top"><strong>'+esc(svProject.boundArea)+'</strong><button type="button" id="sv-btn-missing" class="sv-cov-btn'+(ms>0?' warn':'')+'">'+(ms>0?('漏扫 '+ms+' 户 · 查看 ›'):'已全扫清零')+'</button></div>'
        +'<div class="sv-cov-bar"><div class="sv-cov-fill" style="width:'+pct+'%"></div></div>'
        +'<div class="sv-cov-foot"><span>已扫 '+sc+' / '+tot+' 户（覆盖率 '+pct+'%）</span><button type="button" id="sv-btn-bind-area" class="link-btn">换台区</button></div>'
        +'</div>';
    }else{
      covHtml='<div class="sv-cov-card">'
        +'<div class="sv-cov-top"><strong>未绑定主库台区 · 暂无法自动查漏扫</strong><button type="button" id="sv-btn-bind-area" class="sv-cov-btn">关联台区</button></div>'
        +(svSuggestedArea?'<div class="sv-cov-foot"><span>刚才扫到主库台区：'+esc(svSuggestedArea)+'</span><button type="button" id="sv-btn-quick-bind" class="sv-cov-btn">一键绑定</button></div>':'')
        +'</div>';
    }
    const el=$('survey-screen-project');
    el.innerHTML='<div class="sv-kpi-row">'
      +'<div class="sv-kpi"><strong>'+svProject.totalBoxes+'</strong><small>总表箱</small></div>'
      +'<div class="sv-kpi"><strong>'+svProject.installedMeters+'</strong><small>已装电表</small></div>'
      +'<div class="sv-kpi vac"><strong>'+svProject.vacantSlots+'</strong><small>剩余空位</small></div>'
      +'<div class="sv-kpi"><strong>'+svProject.matchedMeters+'</strong><small>已匹配户号</small></div>'
      +'</div>'
      +covHtml
      +'<div class="sv-toolbar">'
      +'<button type="button" id="sv-btn-new-box" class="primary">'+icon('plus')+'新建表箱采集</button>'
      +'<button type="button" id="sv-btn-rematch">'+icon('db')+'匹配当前数据库</button>'
      +'<button type="button" id="sv-btn-csv">'+icon('download')+'导出台账 CSV</button>'
      +'<button type="button" id="sv-btn-kml">'+icon('map')+'推奥维(按空位)</button>'
      +'<button type="button" id="sv-btn-summary">'+icon('copy')+'复制群汇报</button>'
      +'<button type="button" id="sv-btn-collab">'+icon('link')+'协作包分享/合并</button>'
      +'<button type="button" id="sv-btn-writeback" class="full-span">'+icon('upload')+'一键回写主库（表箱号 + 行列 + GPS + 双图 + 标签）</button>'
      +'</div>'
      +'<div class="sv-filter-row">'
      +[
        ['all','全部 ('+boxes.length+')'],
        ['vac','有空位 ('+svProject.vacancyBoxes+')'],
        ['full','已满箱 ('+svProject.fullBoxes+')'],
        ['inc','缺图/定位 ('+Number(svProject.incompleteBoxes||0)+')'],
        ['haz','有隐患 ('+Number(svProject.hazardBoxes||0)+')'],
        ['unm','待匹配 ('+svProject.unmatchedMeters+'块)']
      ].map(f=>'<button type="button" class="sv-pill'+(svFilter===f[0]?' active':'')+'" data-sv-flt="'+f[0]+'">'+f[1]+'</button>').join('')
      +'</div>'
      +(filtered.length?filtered.map(b=>{
        const m1=b.hasPhoto&&b.photoSha1?'<img class="sv-card-mini-img" src="https://tongshi.local/box-photo?box='+encodeURIComponent('survey:'+b.id)+'&v='+encodeURIComponent(b.photoSha1)+'" alt="表箱">':'';
        const m2=b.hasStreetPhoto&&b.streetPhotoSha1?'<img class="sv-card-mini-img" src="https://tongshi.local/box-photo?box='+encodeURIComponent('survey:'+b.id+':street')+'&v='+encodeURIComponent(b.streetPhotoSha1)+'" alt="街道">':'';
        const bTags=Array.isArray(b.tags)?b.tags:[];
        const missPills=[];
        if(!b.hasGps)missPills.push('<span class="sv-mini-tag miss">缺定位</span>');
        if(!b.hasPhoto)missPills.push('<span class="sv-mini-tag miss">缺近景照</span>');
        if(!b.hasStreetPhoto)missPills.push('<span class="sv-mini-tag miss">缺街道照</span>');
        const tagPills=bTags.slice(0,3).map(t=>'<span class="sv-mini-tag'+(isSurveyHazardTag(t)?' haz':'')+'">'+esc(t)+'</span>');
        if(b.hasHazard&&!bTags.some(isSurveyHazardTag))tagPills.push('<span class="sv-mini-tag haz">表位异常/故障</span>');
        const allChips=missPills.concat(tagPills).join('');
        return '<div class="sv-card" data-sv-bid="'+esc(b.id)+'">'
          +'<div class="sv-card-flex"><div class="sv-card-main">'
          +'<div class="sv-card-top"><strong>'+esc(b.boxNo)+' <small class="detail-note-meta">'+esc(b.specLabel)+'</small></strong>'
          +'<span class="sv-badge '+(b.vacantCount>0?'vac':'full')+'">'+(b.vacantCount>0?'剩 '+b.vacantCount+' 空位 · '+b.installedCount+'/'+b.totalSlots:'已满 · '+b.installedCount+'/'+b.totalSlots)+'</span></div>'
          +'<p class="sv-card-meta">'
          +(b.hasGps?(b.locSource==='manual'?'校准 ±1m':(b.locSource==='network'?'网络 ±'+Math.round(b.accuracy||30)+'m':'卫星 ±'+Math.round(b.accuracy||3)+'m')):'未定位')
          +((b.hasPhoto||b.hasStreetPhoto)?(' · 照片 '+(Number(!!b.hasPhoto)+Number(!!b.hasStreetPhoto))+'/2'):'')
          +(b.unmatchedCount?' · <span class="sv-unmatched-txt">待匹配 '+b.unmatchedCount+'</span>':'')
          +(b.preview?' · '+esc(b.preview):'')+'</p>'
          +(allChips?'<div class="sv-card-tags">'+allChips+'</div>':'')
          +'</div>'
          +((m1||m2)?'<div class="sv-card-thumbs">'+m1+m2+'</div>':'')
          +'</div></div>';
      }).join('')
        :'<div class="sv-card" style="text-align:center">暂无符合筛选的表箱</div>');
    if($('sv-btn-new-box'))$('sv-btn-new-box').onclick=()=>createNewSurveyBox();
    if($('sv-btn-bind-area'))$('sv-btn-bind-area').onclick=()=>openSurveyAreaPickModal();
    if($('sv-btn-missing'))$('sv-btn-missing').onclick=()=>openSurveyMissingModal();
    if($('sv-btn-quick-bind'))$('sv-btn-quick-bind').onclick=()=>{
      if(!svSuggestedArea)return;
      window.TSBridge.call('survey.bindArea',{projectId:svProject.id,boundArea:svSuggestedArea}).then(proj=>{
        svProject=proj;svSuggestedArea='';renderSurveyProject();toast('已一键绑定台区：'+proj.boundArea,{type:'success'});
      }).catch(e=>toast(e.message||'绑定失败',{type:'error'}));
    };
    if($('sv-btn-rematch'))$('sv-btn-rematch').onclick=()=>window.TSBridge.call('survey.rematchDb',{projectId:svProject.id}).then(r=>{
      toast('匹配完成：共 '+r.totalMeters+' 块，已匹配 '+r.matchedNow+' 块（本次新匹配 '+r.newlyMatched+' 块）',{type:'success'});
      loadSurveyProject(svProject.id);
    }).catch(e=>toast(e.message||'匹配失败',{type:'error'}));
    if($('sv-btn-csv'))$('sv-btn-csv').onclick=()=>window.TSBridge.call('survey.exportCsv',{projectId:svProject.id,action:'save'}).catch(e=>toast(e.message||'导出失败',{type:'error'}));
    if($('sv-btn-kml'))$('sv-btn-kml').onclick=()=>window.TSBridge.call('survey.exportKml',{projectId:svProject.id,action:'push',useGcj02:(($('ov-coord-select')&&$('ov-coord-select').value)==='gcj02')}).then(r=>toast('已推送 '+r.pointCount+' 个表箱到奥维'+(Number(r.photoCount||0)>0?'（含 '+r.photoCount+' 张附件图）':''),{type:'success'})).catch(e=>toast(e.message||'导出失败',{type:'error'}));
    if($('sv-btn-summary'))$('sv-btn-summary').onclick=()=>window.TSBridge.call('survey.buildSummary',{projectId:svProject.id}).then(r=>{
      copy(r.text,'台区汇报已复制，可直接发微信群');
    }).catch(e=>toast(e.message||'生成汇报失败',{type:'error'}));
    if($('sv-btn-collab'))$('sv-btn-collab').onclick=()=>$('sv-collab-modal').classList.remove('hidden');
    if($('sv-btn-writeback'))$('sv-btn-writeback').onclick=()=>openConfirmDialog('回写主库？','将把已匹配电表的表箱号、行列位置、高精度 GPS（保护人工校准点）、表箱/街道双图、表箱标签备注及表位状态（光伏/充电桩/待换表）一键同步至当前主库。','立即回写',()=>{
      window.TSBridge.call('survey.writeBackToMainDb',{projectId:svProject.id}).then(r=>{
        toast('回写成功：更新 '+r.updatedRecords+' 户 · 同步 '+r.gpsSyncedBoxes+' 个表箱 GPS',{type:'success'});
        search(false);
      }).catch(e=>toast(e.message||'回写失败',{type:'error'}));
    });
    el.querySelectorAll('[data-sv-flt]').forEach(btn=>btn.onclick=()=>{svFilter=btn.dataset.svFlt;renderSurveyProject();});
    el.querySelectorAll('[data-sv-bid]').forEach(card=>card.onclick=()=>openSurveyBox(card.dataset.svBid));
  }
  function createNewSurveyBox(){
    if(!svProject)return;
    const specs=getSurveySpecs();
    const def=(state.lastSurveySpec&&state.lastSurveySpec.label)?state.lastSurveySpec:(specs.find(s=>s.label==='6位(3×2)')||specs[0]||{label:'6位(3×2)',t:6,r:3,c:2});
    window.TSBridge.call('survey.saveBox',{projectId:svProject.id,specLabel:def.label,totalSlots:def.t,gridRows:def.r,gridCols:def.c}).then(bx=>{
      svBox=bx;svScreen='box';svSwapMode=false;svSwapA=0;svSpecsEditing=false;svTagsEditing=false;svNotesExpanded=false;svShowStreetChain=false;
      renderSurveyBox();
      if($('survey-scroll'))$('survey-scroll').scrollTop=0;
      triggerSurveyAutoLocate(bx.id);
    }).catch(e=>toast(e.message||'新建表箱失败',{type:'error'}));
  }
  function openSurveyBox(bid){
    svScreen='box';svSwapMode=false;svSwapA=0;svSpecsEditing=false;svTagsEditing=false;svNotesExpanded=false;svShowStreetChain=false;
    window.TSBridge.call('survey.getBox',{id:bid}).then(bx=>{
      svBox=bx;renderSurveyBox();
      if($('survey-scroll'))$('survey-scroll').scrollTop=0;
    }).catch(e=>toast(e.message||'加载表箱失败',{type:'error'}));
  }
  function saveSurveyBoxPatch(patch){
    if(!svBox||!svProject)return;
    const p=Object.assign({
      projectId:svProject.id,
      id:svBox.id,
      boxNo:svBox.boxNo,
      specLabel:svBox.specLabel,
      totalSlots:svBox.totalSlots,
      gridRows:svBox.gridRows,
      gridCols:svBox.gridCols,
      remark:svBox.remark,
      tags:Array.isArray(svBox.tags)?svBox.tags:[]
    },patch);
    window.TSBridge.call('survey.saveBox',p).then(bx=>{svBox=bx;renderSurveyBox();}).catch(e=>toast(e.message||'保存失败',{type:'error'}));
  }
  function processSurveyScanResponse(res,targetSlotIndex){
    svBox=res.box;renderSurveyBox();
    if(!svBox.hasGps)triggerSurveyAutoLocate(svBox.id);
    if(res.suggestedArea&&svProject&&!svProject.boundArea)svSuggestedArea=res.suggestedArea;
    const parts=[];
    if(res.added>0)parts.push('录入 '+res.added+' 块'+(res.matched?'（匹配 '+res.matched+' 块）':'（待导库匹配）'));
    if(res.movedFromOther>0)parts.push('移入 '+res.movedFromOther+' 块');
    if(res.autoFilledBoxNo)parts.push('自动填箱号');
    if(res.dupSkipped>0)parts.push('跳过本箱重扫 '+res.dupSkipped);
    const rej=Array.isArray(res.rejectedCodes)?res.rejectedCodes:[];
    if(rej.length>0)parts.push('已拦截 '+rej.length+' 条乱码条码');
    const dups=Array.isArray(res.dupInOtherBox)?res.dupInOtherBox:[];
    if(parts.length){
      toast(parts.join(' · '),{type:rej.length?'warning':'success'});
    }else if(!dups.length&&res.dupSkipped>0){
      toast('所扫资产号均已在本表箱中，未重复录入');
    }
    if(dups.length>0){
      const lines=dups.slice(0,3).map(d=>'· 尾号 '+String(d.code||'').slice(-6)+' 已在「'+esc(d.otherBoxNo)+'」'+esc(d.otherPos)+' 位').join('<br>');
      const extra=dups.length>3?('<br>等共 '+dups.length+' 块电表'):'';
      openConfirmDialog(
        '发现跨箱重复电表（已拦截）',
        lines+extra+'<br><br>是否把它们从原表箱移入当前表箱「'+esc(svBox.boxNo)+'」？',
        '移入当前表箱',
        ()=>{
          window.TSBridge.call('survey.scanOrAddMeters',{
            projectId:svProject.id,
            boxId:svBox.id,
            barcodes:dups.map(d=>d.code),
            targetSlotIndex:Number(targetSlotIndex||0),
            forceMoveDup:true
          }).then(r2=>processSurveyScanResponse(r2,targetSlotIndex)).catch(e=>toast(e.message||'移入失败',{type:'error'}));
        }
      );
    }
  }
  function renderSurveyBox(){
    if(!svBox)return;syncSurveyHeader();
    const el=$('survey-screen-box');
    const specs=getSurveySpecs();
    const tagPool=getSurveyBoxTagPool();
    const slotPool=getSurveySlotTagPool();
    const cols=Math.max(1,Math.min(8,Number(svBox.gridCols||2)));
    const slots=Array.isArray(svBox.slots)?svBox.slots:[];
    const maxRow=slots.reduce((m,s)=>Math.max(m,Number(s.rowNo||1)),Math.max(1,Number(svBox.gridRows||1)));
    const visualSlots=[];
    for(let r=maxRow;r>=1;r--){
      for(let c=1;c<=cols;c++){
        const hit=slots.find(s=>Number(s.rowNo)===r&&Number(s.colNo)===c);
        visualSlots.push(hit||{_spacer:true,rowNo:r,colNo:c});
      }
    }
    const isAutoLocating=!svBox.hasGps&&silentUpgradingKey==='survey:'+svBox.id;
    const gpsTag=svBox.locSource==='manual'?'校准 ±1m':(svBox.locSource==='network'?(silentUpgradingKey==='survey:'+svBox.id?'网络 ±'+Math.round(svBox.accuracy||30)+'m·升精中…':'网络 ±'+Math.round(svBox.accuracy||30)+'m'):'卫星 ±'+Math.round(svBox.accuracy||3)+'m');
    const gpsTxt=svBox.hasGps?(Number(svBox.lat).toFixed(6)+', '+Number(svBox.lng).toFixed(6)+' ('+gpsTag+')'):(isAutoLocating?'正在后台自动定位中…':'尚未记录位置');
    const selSlotObj=svSwapA?slots.find(x=>x.slotIndex===svSwapA):null;
    const curTags=Array.isArray(svBox.tags)?svBox.tags:[];
    const specChipsHtml=specs.map((sp,i)=>{
      const act=svBox.specLabel===sp.label?' active':'';
      return '<span class="ts-jchip'+act+'" data-jchip-idx="'+i+'" role="button" tabindex="0">'+esc(sp.label)
        +'<button type="button" class="ts-jchip-x" data-jchip-del="'+i+'" aria-label="删除 '+esc(sp.label)+'">×</button></span>';
    }).join('');
    const boxTagChipsHtml=tagPool.map((t,i)=>{
      const haz=isSurveyHazardTag(t)?' hazard':'';
      const act=curTags.includes(t)?' active':'';
      return '<span class="ts-jchip'+haz+act+'" data-jchip-idx="'+i+'" role="button" tabindex="0">'+esc(t)
        +'<button type="button" class="ts-jchip-x" data-jchip-del="'+i+'" aria-label="删除 '+esc(t)+'">×</button></span>';
    }).join('');
    const notePreviewHtml=curTags.length
      ?curTags.slice(0,3).map(t=>'<span class="sv-mini-tag'+(isSurveyHazardTag(t)?' haz':'')+'">'+esc(t)+'</span>').join('')+(curTags.length>3?'<span class="sv-mini-tag">+'+(curTags.length-3)+'</span>':'')
      :(svBox.remark?'<span class="sv-mini-tag">'+esc(svBox.remark.slice(0,12))+'</span>':'<span class="sv-collapse-placeholder">点展开快捷标签 / 方位备注</span>');
    const gpsNavBtns=svBox.hasGps?'<button type="button" id="sv-nav-btn" class="detail-gps-tune-btn">导航</button><button type="button" id="sv-ovital-btn" class="detail-gps-tune-btn">奥维</button>':'';
    el.innerHTML='<div class="sv-card sv-meta-card">'
      +'<div class="sv-meta-row1">'
      +'<input id="sv-boxno-in" class="sv-boxno-input" value="'+esc(svBox.boxNo)+'" placeholder="表箱编号 / 22位箱号">'
      +'<button type="button" id="sv-spec-toggle" class="sv-spec-toggle">'+esc(svBox.specLabel)+(svSpecsExpanded?' ▴':' ▾')+'</button>'
      +'</div>'
      +(svSpecsExpanded?'<div class="sv-spec-panel">'
        +'<div class="ts-jchip-bar"><span>'+(svSpecsEditing?'摇晃编辑中：点右上角 × 删除规格':'长按任意规格可摇晃删除')+'</span>'
        +(svSpecsEditing?'<span style="display:flex;gap:5px"><button type="button" id="sv-spec-reset" class="ts-jchip-reset">恢复默认</button><button type="button" id="sv-spec-done" class="ts-jchip-done">完成</button></span>':'')
        +'</div>'
        +'<div id="sv-spec-jgroup" class="ts-jchip-group'+(svSpecsEditing?' editing':'')+'">'+specChipsHtml
        +(!svSpecsEditing?'<button type="button" id="sv-spec-add" class="ts-jchip-add">+ 新增规格</button>':'')
        +'</div></div>':'')
      +'<div class="sv-gps-strip"><span class="sv-gps-txt">'+esc(gpsTxt)+'</span><span class="sv-gps-actions"><button type="button" id="sv-gps-btn" class="detail-gps-tune-btn">定位</button><button type="button" id="sv-pin-btn" class="detail-gps-tune-btn">微调</button>'+gpsNavBtns+'</span></div>'
      +'<button type="button" id="sv-notes-toggle" class="sv-collapse-row" aria-expanded="'+String(svNotesExpanded)+'">'
      +'<span class="sv-collapse-left"><span>现场便签</span>'+notePreviewHtml+'</span>'
      +'<span class="sv-collapse-arrow">'+(svNotesExpanded?'收起 ▴':'展开 ▾')+'</span>'
      +'</button>'
      +(svNotesExpanded?'<div class="sv-collapse-body">'
        +'<div class="ts-jchip-bar"><span>'+(svTagsEditing?'摇晃编辑中：点右上角 × 删除标签':'长按任意标签可摇晃删除 · 同步主库')+'</span>'
        +(svTagsEditing?'<span style="display:flex;gap:5px"><button type="button" id="sv-btag-reset" class="ts-jchip-reset">恢复默认</button><button type="button" id="sv-btag-done" class="ts-jchip-done">完成</button></span>':'')
        +'</div>'
        +'<div id="sv-btag-jgroup" class="ts-jchip-group'+(svTagsEditing?' editing':'')+'">'+boxTagChipsHtml
        +(!svTagsEditing?'<button type="button" id="sv-btag-add" class="ts-jchip-add">+ 新增标签</button>':'')
        +'</div>'
        +'<input id="sv-remark-in" class="modal-input" style="margin:8px 0 0" value="'+esc(svBox.remark||'')+'" placeholder="补充方位备注（选填，点上方标签已够用）">'
        +'</div>':'')
      +'</div>'
      +'<div class="sv-grid-head"><strong>箱内表位 · 自下而上 (1-1在左下)</strong><span>已装 '+svBox.installedCount+'/'+svBox.totalSlots+(svBox.disabledCount?' · 故障 '+svBox.disabledCount:'')+' · 剩 '+svBox.vacantCount+' 空位</span></div>'
      +'<div class="sv-grid-aux">'
      +'<button type="button" id="sv-manual-add">'+icon('plus')+'手输资产号</button>'
      +'<button type="button" id="sv-swap-toggle"'+(svSwapMode?' class="active"':'')+'>'+icon('swap')+(svSwapMode?(selSlotObj?'已选 '+slotCode(selSlotObj)+'，点另一格':'点两格对调(再点取消)'):'位置对调')+'</button>'
      +'</div>'
      +'<div class="sv-grid" style="grid-template-columns:repeat('+Math.min(4,cols)+',1fr)">'
      +visualSlots.map(s=>{
        if(s._spacer)return '<div class="sv-cell-spacer" aria-hidden="true"></div>';
        const code=slotCode(s);
        const selCls=(svSwapMode&&svSwapA===s.slotIndex)?' swap-sel':'';
        if(s.state==='disabled')return '<button type="button" class="sv-cell disabled'+selCls+'" data-sv-slot="'+s.slotIndex+'"><span class="sv-cell-pos">'+code+'</span><strong>故障位</strong><small>点恢复</small></button>';
        if(s.state==='meter'){
          const tail=String(s.asset||'').slice(-6);
          const stOpt=slotPool.find(o=>o.id===s.slotStatus)||SV_SLOT_STATUS_OPTS.find(o=>o.id===s.slotStatus);
          const stPill=stOpt?('<span class="sv-cell-st'+(stOpt.cls?' '+stOpt.cls:'')+'">'+esc(stOpt.short||stOpt.label)+'</span>'):(s.slotStatus?'<span class="sv-cell-st">'+esc(String(s.slotStatus).replace(/^custom_/,''))+'</span>':'');
          return '<button type="button" class="sv-cell meter'+(s.matchedDb?'':' unmatched')+selCls+'" data-sv-slot="'+s.slotIndex+'">'
            +'<span class="sv-cell-pos">'+code+(s.matchedDb?' · 已扫':' · 待匹配')+stPill+'</span>'
            +'<span class="sv-cell-name">'+esc(s.custName||(s.slotNote||'未匹配户名'))+'</span>'
            +'<span class="sv-cell-tail">尾 '+esc(tail)+'</span>'
            +'<span class="sv-cell-sub">'+esc(s.slotNote||s.account||'点标状态/编辑')+'</span></button>';
        }
        return '<button type="button" class="sv-cell empty'+selCls+'" data-sv-slot="'+s.slotIndex+'"><span class="sv-cell-pos">'+code+'</span><strong>+ 空位</strong></button>';
      }).join('')+'</div>'
      +'<div class="sv-card sv-photo-card">'
      +'<div class="sv-photo-card-head"><span>表箱照片留证</span><small>随奥维 KMZ & 主库同步</small></div>'
      +'<div class="dual-photo-grid">'
      +buildDualPhotoCardHtml('survey:'+svBox.id,svBox.hasPhoto?{sha1:svBox.photoSha1||'1'}:null,'表箱近景照','拍表箱外观/挂锁','box')
      +buildDualPhotoCardHtml('survey:'+svBox.id+':street',svBox.hasStreetPhoto?{sha1:svBox.streetPhotoSha1||'1'}:null,'街道远景照','拍路口/门牌认路','street')
      +'</div>'
      +'</div>';
    bindBoxSharedCardEvents(el,()=>null);
    if($('sv-nav-btn'))$('sv-nav-btn').onclick=()=>{if(svBox&&svBox.hasGps)native('navigateTo',[Number(svBox.lat),Number(svBox.lng),svBox.boxNo,svBox.remark||'']);};
    if($('sv-ovital-btn'))$('sv-ovital-btn').onclick=()=>{
      if(!svBox||!svBox.hasGps||!window.TSBridge||!window.TSBridge.available())return;
      const useGcj=(($('ov-coord-select')&&$('ov-coord-select').value)==='gcj02');
      window.TSBridge.call('ovital.openPoint',{
        lat:Number(svBox.lat),lng:Number(svBox.lng),
        label:svBox.boxNo+' ['+svBox.specLabel+']',
        category:svBox.vacantCount>0?'normal':'three',
        useGcj02:useGcj,
        boxAsset:'survey:'+svBox.id,
        desc:'已装 '+svBox.installedCount+'/'+svBox.totalSlots+' · 剩余 '+svBox.vacantCount+' 空位'+(svBox.remark?' · '+svBox.remark:'')
      }).then(()=>toast('已调起奥维地图查看此表箱',{type:'success'})).catch(e=>toast(e.message||'调起奥维失败',{type:'error'}));
    };
    if($('sv-notes-toggle'))$('sv-notes-toggle').onclick=()=>{svNotesExpanded=!svNotesExpanded;if(!svNotesExpanded)svTagsEditing=false;renderSurveyBox();};
    if($('sv-btag-jgroup')){
      bindJiggleChipGroup($('sv-btag-jgroup'),{
        editing:svTagsEditing,
        onEnterEdit:()=>{svTagsEditing=true;renderSurveyBox();},
        onToggle:idx=>{
          const t=tagPool[idx];if(!t)return;
          const set=new Set(Array.isArray(svBox.tags)?svBox.tags:[]);
          if(set.has(t))set.delete(t);else set.add(t);
          saveSurveyBoxPatch({tags:Array.from(set)});
        },
        onDelete:idx=>{
          if(tagPool.length<=1){toast('至少保留 1 个快速标签');return;}
          const removed=tagPool[idx];
          const next=tagPool.filter((_,i)=>i!==idx);
          saveSurveyBoxTagPool(next);
          renderSurveyBox();
          toast('已删除标签：'+(removed||''));
        }
      });
    }
    if($('sv-btag-done'))$('sv-btag-done').onclick=()=>{svTagsEditing=false;renderSurveyBox();};
    if($('sv-btag-reset'))$('sv-btag-reset').onclick=()=>{saveSurveyBoxTagPool(SV_BOX_ACCESS_TAGS.concat(SV_BOX_HAZARD_TAGS));svTagsEditing=false;renderSurveyBox();toast('已恢复默认现场便签');};
    if($('sv-btag-add'))$('sv-btag-add').onclick=()=>openInputModal({title:'新增快速标签',desc:'输入常用进场/隐患标签（含“⚠”或“坏/老化/锈”自动高亮隐患）',placeholder:'如：需找村委开门 或 ⚠ 盖板破损',value:''},val=>{
      const v=String(val||'').trim().slice(0,18);if(!v)return;
      const cur=getSurveyBoxTagPool().slice();
      if(!cur.includes(v)){cur.push(v);saveSurveyBoxTagPool(cur);}
      const set=new Set(Array.isArray(svBox.tags)?svBox.tags:[]);
      set.add(v);
      saveSurveyBoxPatch({tags:Array.from(set)});
      toast('已新增并选中标签：'+v,{type:'success'});
    });
    if($('sv-spec-toggle'))$('sv-spec-toggle').onclick=()=>{svSpecsExpanded=!svSpecsExpanded;if(!svSpecsExpanded)svSpecsEditing=false;renderSurveyBox();};
    if($('sv-spec-add-inline'))$('sv-spec-add-inline').onclick=()=>{svSpecsExpanded=true;renderSurveyBox();};
    if($('sv-spec-jgroup')){
      bindJiggleChipGroup($('sv-spec-jgroup'),{
        editing:svSpecsEditing,
        onEnterEdit:()=>{svSpecsEditing=true;renderSurveyBox();},
        onToggle:idx=>{
          const sp=specs[idx];
          if(sp){
            rememberLastSurveySpec(sp);
            saveSurveyBoxPatch({specLabel:sp.label,totalSlots:sp.t,gridRows:sp.r,gridCols:sp.c});
          }
        },
        onDelete:idx=>{
          if(specs.length<=1){toast('至少保留 1 个表箱规格');return;}
          const removed=specs[idx];
          const next=specs.filter((_,i)=>i!==idx);
          saveSurveySpecs(next);
          renderSurveyBox();
          toast('已删除规格：'+(removed?removed.label:''));
        }
      });
    }
    if($('sv-spec-done'))$('sv-spec-done').onclick=()=>{svSpecsEditing=false;renderSurveyBox();};
    if($('sv-spec-reset'))$('sv-spec-reset').onclick=()=>{saveSurveySpecs(DEFAULT_SV_SPECS.map(s=>Object.assign({},s)));svSpecsEditing=false;renderSurveyBox();toast('已恢复默认表箱规格');};
    if($('sv-spec-add'))$('sv-spec-add').onclick=()=>openInputModal({title:'新增并固定表箱规格',desc:'格式：行x列（可选加前缀名），如：3x2、5x2、三相3x2',placeholder:'如 5x2 或 3x2',value:svBox.gridRows+'x'+svBox.gridCols},val=>{
      const raw=String(val||'').trim();
      const m=raw.match(/^(.*?)(\d+)\s*[xX×*,\s]\s*(\d+)$/);
      if(!m){toast('请输入如 3x2、5x2 或 三相3x2 的格式');return;}
      const prefix=m[1].trim();
      const r=Math.max(1,Math.min(12,Number(m[2]))),c=Math.max(1,Math.min(8,Number(m[3])));
      const t=r*c;
      const label=prefix?(prefix+t+'位('+r+'×'+c+')'):(t+'位('+r+'×'+c+')');
      const cur=getSurveySpecs().slice();
      if(!cur.some(s=>s.label===label)){
        cur.push({label,t,r,c});
        saveSurveySpecs(cur);
      }
      rememberLastSurveySpec({label,t,r,c});
      saveSurveyBoxPatch({specLabel:label,totalSlots:t,gridRows:r,gridCols:c});
      toast('已固定并切换至：'+label,{type:'success'});
    });
    if($('sv-boxno-in'))$('sv-boxno-in').onchange=()=>saveSurveyBoxPatch({boxNo:$('sv-boxno-in').value.trim()||svBox.boxNo});
    if($('sv-remark-in'))$('sv-remark-in').onchange=()=>saveSurveyBoxPatch({remark:$('sv-remark-in').value.trim()});
    if($('sv-scan-boxno'))$('sv-scan-boxno').onclick=()=>native('scanForSurvey',[false,JSON.stringify({action:'boxNo'})]);
    if($('sv-gps-btn'))$('sv-gps-btn').onclick=()=>triggerFastLocate({targetMode:'survey',boxId:svBox.id});
    if($('sv-pin-btn'))$('sv-pin-btn').onclick=()=>{
      if(svBox.hasGps)openPinTuner({targetMode:'survey',lat:svBox.lat,lng:svBox.lng,hintSource:'saved'});
      else openSmartPinTuner({targetMode:'survey'});
    };
    if($('sv-batch-scan'))$('sv-batch-scan').onclick=()=>native('scanForSurvey',[true,JSON.stringify({action:'meters',targetSlotIndex:0})]);
    if($('sv-manual-add'))$('sv-manual-add').onclick=()=>openInputModal({title:'手输电表资产号',desc:'输入单个资产号，按 1-1 → 1-2 → 2-1 顺序填入空位',placeholder:'22位电表资产号',value:''},val=>{
      const v=String(val||'').trim();if(!v)return;
      window.TSBridge.call('survey.scanOrAddMeters',{projectId:svProject.id,boxId:svBox.id,barcodes:[v],targetSlotIndex:0,strictPrefix:!!state.surveyStrictPrefix}).then(res=>{
        processSurveyScanResponse(res,0);
      }).catch(e=>toast(e.message||'录入失败',{type:'error'}));
    });
    if($('sv-swap-toggle'))$('sv-swap-toggle').onclick=()=>{svSwapMode=!svSwapMode;svSwapA=0;renderSurveyBox();};
    el.querySelectorAll('[data-sv-slot]').forEach(cell=>cell.onclick=()=>{
      const idx=Number(cell.dataset.svSlot);
      if(svSwapMode){
        if(!svSwapA){svSwapA=idx;renderSurveyBox();return;}
        if(svSwapA===idx){svSwapA=0;renderSurveyBox();return;}
        window.TSBridge.call('survey.swapSlots',{boxId:svBox.id,slotA:svSwapA,slotB:idx}).then(bx=>{
          svBox=bx;svSwapMode=false;svSwapA=0;renderSurveyBox();toast('已对调表位',{type:'success'});
        });
        return;
      }
      const s=slots.find(x=>x.slotIndex===idx);
      if(s)openSurveySlotModal(s);
    });
  }
  function renderSlotQuickChips(){
    const host=$('sv-slot-quick-chips');if(!host)return;
    const pool=getSurveySlotTagPool();
    host.className='ts-jchip-group'+(svSlotTagsEditing?' editing':'');
    host.innerHTML=pool.map((o,i)=>'<span class="ts-jchip'+(o.hazard?' hazard':'')+(svEditingSlotStatus===o.id?' active':'')+'" data-jchip-idx="'+i+'" role="button" tabindex="0">'+esc(o.label)
      +'<button type="button" class="ts-jchip-x" data-jchip-del="'+i+'" aria-label="删除 '+esc(o.label)+'">×</button></span>').join('')
      +(svSlotTagsEditing?'<button type="button" id="sv-sst-reset" class="ts-jchip-reset">恢复默认</button><button type="button" id="sv-sst-done" class="ts-jchip-done">✓ 完成</button>'
        :'<button type="button" id="sv-sst-add" class="ts-jchip-add">+ 新增</button>');
    bindJiggleChipGroup(host,{
      editing:svSlotTagsEditing,
      onEnterEdit:()=>{svSlotTagsEditing=true;renderSlotQuickChips();},
      onToggle:idx=>{
        const o=pool[idx];if(!o)return;
        svEditingSlotStatus=(svEditingSlotStatus===o.id)?'':o.id;
        renderSlotQuickChips();
      },
      onDelete:idx=>{
        if(pool.length<=1){toast('至少保留 1 个状态标签');return;}
        const removed=pool[idx];
        if(removed&&svEditingSlotStatus===removed.id)svEditingSlotStatus='';
        saveSurveySlotTagPool(pool.filter((_,i)=>i!==idx));
        renderSlotQuickChips();
        toast('已删除状态标签：'+(removed?removed.label:''));
      }
    });
    if($('sv-sst-done'))$('sv-sst-done').onclick=()=>{svSlotTagsEditing=false;renderSlotQuickChips();};
    if($('sv-sst-reset'))$('sv-sst-reset').onclick=()=>{saveSurveySlotTagPool(SV_SLOT_STATUS_OPTS.map(o=>Object.assign({},o)));svSlotTagsEditing=false;renderSlotQuickChips();toast('已恢复默认表位标签');};
    if($('sv-sst-add'))$('sv-sst-add').onclick=()=>openInputModal({title:'新增表位快捷标签',desc:'输入常用表位状态（如：需改线、表盖破损）',placeholder:'标签名称',value:''},val=>{
      const v=String(val||'').trim().slice(0,12);if(!v)return;
      const cur=getSurveySlotTagPool().slice();
      const id='custom_'+v;
      if(!cur.some(x=>x.label===v)){
        cur.push({id,label:v,short:v.slice(0,4),hazard:isSurveyHazardTag(v)});
        saveSurveySlotTagPool(cur);
      }
      svEditingSlotStatus=id;
      renderSlotQuickChips();
      toast('已新增表位标签：'+v,{type:'success'});
    });
  }
  function openSurveySlotModal(s){
    svEditingSlot=s;
    svEditingSlotStatus=s.slotStatus||'';
    svSlotTagsEditing=false;
    $('sv-slot-title').textContent='表位 '+slotCode(s)+'（#'+s.slotIndex+'）';
    const dBtn=$('sv-slot-detail-btn');
    if(dBtn){
      const canJump=(s.state==='meter'&&!!(s.matchedDb||s.asset||s.account));
      dBtn.classList.toggle('hidden',!canJump);
      if(canJump)dBtn.textContent='查看主库用户详情 / 拨号'+(s.custName?'（'+s.custName+'）':'')+' ›';
    }
    $('sv-slot-asset').value=s.asset||'';
    $('sv-slot-name').value=s.custName||'';
    $('sv-slot-note').value=s.slotNote||'';
    $('sv-slot-disable-btn').textContent=s.state==='disabled'?'恢复为空位':'标故障位';
    renderSlotQuickChips();
    $('survey-slot-modal').classList.remove('hidden');
  }
  if($('sv-slot-detail-btn'))$('sv-slot-detail-btn').onclick=()=>{
    if(!svEditingSlot||!window.TSBridge||!window.TSBridge.available())return;
    window.TSBridge.call('survey.findMainRecord',{asset:svEditingSlot.asset||'',account:svEditingSlot.account||''}).then(r=>{
      if(r&&Number(r.recordId||0)>0){
        $('survey-slot-modal').classList.add('hidden');
        openDetail({id:Number(r.recordId),name:r.name||svEditingSlot.custName||''},false);
      }else{
        toast('当前主库未找到该户，请先导库或匹配数据库');
      }
    }).catch(e=>toast(e.message||'查询主库失败',{type:'error'}));
  };
  if($('sv-slot-cancel-btn'))$('sv-slot-cancel-btn').onclick=()=>$('survey-slot-modal').classList.add('hidden');
  if($('survey-slot-modal'))$('survey-slot-modal').addEventListener('click',e=>{if(e.target===$('survey-slot-modal'))$('survey-slot-modal').classList.add('hidden');});
  if($('sv-slot-scan-btn'))$('sv-slot-scan-btn').onclick=()=>{
    if(!svEditingSlot)return;
    $('survey-slot-modal').classList.add('hidden');
    native('scanForSurvey',[false,JSON.stringify({action:'meters',targetSlotIndex:svEditingSlot.slotIndex})]);
  };
  if($('sv-slot-disable-btn'))$('sv-slot-disable-btn').onclick=()=>{
    if(!svEditingSlot||!svBox)return;
    const nextState=svEditingSlot.state==='disabled'?'empty':'disabled';
    window.TSBridge.call('survey.updateSlot',{boxId:svBox.id,slotIndex:svEditingSlot.slotIndex,state:nextState}).then(bx=>{
      svBox=bx;$('survey-slot-modal').classList.add('hidden');renderSurveyBox();
    });
  };
  if($('sv-slot-clear-btn'))$('sv-slot-clear-btn').onclick=()=>{
    if(!svEditingSlot||!svBox)return;
    window.TSBridge.call('survey.updateSlot',{boxId:svBox.id,slotIndex:svEditingSlot.slotIndex,state:'empty'}).then(bx=>{
      svBox=bx;$('survey-slot-modal').classList.add('hidden');renderSurveyBox();
    });
  };
  if($('sv-slot-save-btn'))$('sv-slot-save-btn').onclick=()=>{
    if(!svEditingSlot||!svBox)return;
    const asset=$('sv-slot-asset').value.trim(),custName=$('sv-slot-name').value.trim(),slotNote=$('sv-slot-note').value.trim();
    const hasAny=!!(asset||custName||slotNote||svEditingSlotStatus);
    window.TSBridge.call('survey.updateSlot',{boxId:svBox.id,slotIndex:svEditingSlot.slotIndex,state:hasAny?'meter':'empty',asset,custName,slotNote,slotStatus:svEditingSlotStatus,account:svEditingSlot.account||'',matchedDb:!!svEditingSlot.matchedDb}).then(bx=>{
      svBox=bx;$('survey-slot-modal').classList.add('hidden');renderSurveyBox();toast('表位已更新',{type:'success'});
    });
  };
  function handleSurveyScanResult(data){
    if(!data||!Array.isArray(data.barcodes)||!data.barcodes.length||!svBox)return;
    let ctx={};try{ctx=JSON.parse(data.ctx||'{}');}catch(e){}
    if(ctx.action==='boxNo'){
      const scannedBoxNo=String(data.barcodes[0]).trim();
      saveSurveyBoxPatch({boxNo:scannedBoxNo});
      toast('已扫入表箱号',{type:'success'});
      if(Number(svBox.installedCount||0)===0){
        window.TSBridge.call('survey.lookupBoxInMainDb',{boxNo:scannedBoxNo}).then(r=>{
          if(r&&Number(r.count||0)>0){
            openConfirmDialog(
              '主库查到该表箱原有 '+r.count+' 块电表',
              '是否一键预填箱内电表资产号、户名与行列？现场只需核对有变动的表位即可，省去重复连扫。',
              '一键预填 '+r.count+' 块表',
              ()=>{
                window.TSBridge.call('survey.prefillBoxFromMainDb',{projectId:svProject.id,boxId:svBox.id,boxNo:scannedBoxNo}).then(pr=>{
                  svBox=pr.box;renderSurveyBox();
                  if(!svBox.hasGps)triggerSurveyAutoLocate(svBox.id);
                  if(pr.suggestedArea&&svProject&&!svProject.boundArea)svSuggestedArea=pr.suggestedArea;
                  toast('已从主库预填 '+pr.added+' 块电表，请现场核对',{type:'success'});
                }).catch(e=>toast(e.message||'预填失败',{type:'error'}));
              }
            );
          }
        }).catch(()=>{});
      }
      return;
    }
    const tSlot=Number(ctx.targetSlotIndex||0);
    window.TSBridge.call('survey.scanOrAddMeters',{projectId:svProject.id,boxId:svBox.id,barcodes:data.barcodes,targetSlotIndex:tSlot,strictPrefix:!!state.surveyStrictPrefix}).then(res=>{
      processSurveyScanResponse(res,tSlot);
    }).catch(e=>toast(e.message||'扫码录入失败',{type:'error'}));
  }

  setTimeout(window.onNativeReady,0);
})();
