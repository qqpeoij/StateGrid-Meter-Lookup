# UI_STYLE.md — 电能表速查「精密仪表 · 工业深蓝」设计系统规范

> **设计方案**：方案二「精密仪表 · 冷静工业深蓝 + 底部拇指扫码坞」
> **适用范围**：主 App（`app/src/main/assets/{index.html,app.css,app.js}`）、共享基座（`assets/shared/*`）、台区核表小工具（`assets/metercheck/*`）、宿主窗口外观（`MainActivity.java`、`MeterCheckActivity.java`、`res/values/styles.xml`）
> **核心理念**：克制、锐利、高辨识度的现代工业级实用工具风 —— 强光直射清晰抗反光、暗光楼道阶层护眼、单手高频操作全落拇指热区、5 档字号（含长辈超大档）全量无截断适配。

---

## 1. 色彩令牌（Single Source of Truth: `assets/shared/tokens.css`）

全站所有页面、弹窗、小工具**必须唯一引用 `--ts-*` 变量**，严禁新增硬编码十六进制色值；深色模式必须严格挂载在 `body[data-theme="dark"]` 与 `#app[data-theme="dark"]`（同时同步 `:root[data-theme="dark"]`，禁止 `body.theme-dark`）。

### 1.1 户外强光浅色模式（Light · 默认）

| 语义用途 | Token | 色值 | 说明 |
|---|---|---|---|
| 画布底色 / 窗口背景 | `--ts-bg` | `#F1F4F8` | 冷石板灰白，与纯白卡片形成清晰边界；同步 `styles.xml` & `MainActivity` |
| 卡片主表面 | `--ts-surface` | `#FFFFFF` | 纯白高对比卡片 |
| 弱凹槽 / 表头 / 控件底 | `--ts-surface-2` | `#E8EEF5` | 分段控制器底槽、数据格左栏、次级卡片底 |
| 主边框 / 细分割线 | `--ts-line` / `--ts-line-soft` | `#D0DAE6` / `#E4EBF2` | 锐利 1px 工业描边 |
| 标题墨色 / 正文 / 辅文 / 弱文 | `--ts-ink` / `--ts-text` / `--ts-sub` / `--ts-muted` | `#0F172A` / `#1E293B` / `#475569` / `#64748B` | 强光可读高对比阶梯 |
| 工业深蓝主色 / 按压态 / 浅底 | `--ts-primary` / `--ts-primary-dark` / `--ts-primary-soft` | `#1A4E8A` / `#123966` / `#E8F0FA` | 核心按钮、选中态、尾号高亮、当前聚焦 |
| 语义绿（已扫 / 已核实 / 人工校准） | `--ts-green` / `--ts-green-soft` / `--ts-green-ink` | `#16A34A` / `#DCFCE7` / `#166534` | 与蓝色主控 100% 通道分离 |
| 语义琥珀（漏扫 / 待匹配 / 光伏 / 预警） | `--ts-amber` / `--ts-amber-soft` / `--ts-amber-ink` | `#D97706` / `#FEF3C7` / `#92400E` | 强提醒与虚线待核对 |
| 语义红（故障 / 危险删除） | `--ts-red` / `--ts-red-soft` / `--ts-red-ink` | `#DC2626` / `#FEE2E2` / `#991B1B` | 故障、破坏性操作 |
| 语义紫（今日任务徽章） | `--ts-purple` / `--ts-purple-soft` / `--ts-purple-ink` | `#6D28D9` / `#EDE9FE` / `#5B21B6` | 任务待办快捷识别 |

### 1.2 昏暗楼道深色模式（Dark · `[data-theme="dark"]`）

| 语义用途 | Token | 色值 | 说明 |
|---|---|---|---|
| 画布底色 / 窗口背景 | `--ts-bg` | `#0C1117` | 冷曜石黑底，同步 `MainActivity` & `MeterCheckActivity` |
| 卡片阶层表面 | `--ts-surface` | `#151D28` | 与画布拉开明显阶差，杜绝发闷粘连 |
| 次级凹槽 / 控件底 | `--ts-surface-2` | `#1C2736` | 表单输入、数据格左栏、分段底槽 |
| 锐利边框 / 细分割线 | `--ts-line` / `--ts-line-soft` | `#29374A` / `#1F2B3B` | 清晰的暗光边缘 |
| 标题 / 正文 / 辅文 / 弱文 | `--ts-ink` / `--ts-text` / `--ts-sub` / `--ts-muted` | `#F1F5F9` / `#DCE5F0` / `#9FB0C4` / `#7F93AA` | 暗光护眼不刺眼 |
| 晴空蓝主高亮 / 实心按钮 / 浅底 | `--ts-primary` / `--ts-primary-btn` / `--ts-primary-soft` | `#58A6FF` / `#1F5EA8` / `#14263D` | 暗色文字用 `#58A6FF`，实心按钮用 `#1F5EA8` 配白字保对比度 |
| 语义绿 / 琥珀 / 红（暗色） | `--ts-green` / `--ts-amber` / `--ts-red` | `#22C55E` / `#F59E0B` / `#F87171` | 搭配 `#0F271B` / `#2A1F0E` / `#36181A` 暗底 |

### 1.3 户外强光高对比模式（`[data-contrast="high"]`）
- 浅色下：`--ts-line: #94A8BE`、`--ts-muted: #334155`、`--ts-sub: #1E293B`、`--ts-primary: #123D70`，所有卡片与按钮边框自动升格为 `1.5px`。
- 深色下：`--ts-line: #4B627E`、`--ts-muted: #B8C7D9`、`--ts-primary: #79B8FF`，边框同步 `1.5px`。

---

## 2. 排版、等宽数字与 5 档字号缩放规范

1. **字号引擎唯一来源**：Android 宿主强制锁定 `WebSettings.setTextZoom(100)` 与 `Configuration.fontScale = 1.0f`（含主 App 与「台区核表」），全站仅由 `[data-font]` 驱动 `--ts-font-scale`：
   - `compact`（小号）：`0.92`
   - `normal`（标准）：`1.00`
   - `medium`（偏大）：`1.08`
   - `large`（大字号）：`1.16`
   - `xlarge`（超大 · 长辈模式）：`1.26`
2. **禁止固定高度截断**：任何承载中文标题、标签、搜索框、操作按钮、宫格单元格的容器严禁写死不可扩展的 `height`（改用 `min-height` + `padding` + 允许合理折行）；严禁使用 `!important` 覆盖字号或控件高度（彻底移除历史 `.ts-v4-compact !important` 补丁）。
3. **等宽数字与尾号提权**：
   - 所有户号、22 位电表/表箱资产号、手机号、GPS 坐标、统计计数全部强制 `font-variant-numeric: tabular-nums`。
   - 22 位电表资产号在首页数据格与详情页核心卡统一做视觉分段：**浅灰等宽前缀 + 工业深蓝软底加粗后 5 位尾号**（`.asset-prefix` + `.asset-tail`），一瞥完成尾号核对。

---

## 3. 圆角、边框、阴影与性能红线

- **克制工业圆角**：小控件/徽章 `6~8px`（`--ts-radius-xs/sm`）、卡片 `10~12px`（`--ts-radius-md`）、弹窗 `16px`（`--ts-radius-lg`）；杜绝 24px+ 膨大圆角浪费屏幕空间。
- **清晰层次不靠重阴影**：浅色卡片统一 `1px solid var(--ts-line)` + 极轻 `0 1px 2px rgba(15,23,42,0.04)`；严禁大面积发光阴影与紫蓝霓虹渐变。
- **性能零退化铁律**：
  - 全站**零 `backdrop-filter: blur(...)`**，遮罩层一律使用纯色高对比半透（`rgba(10, 16, 26, 0.56)`）消除低端机 GPU 合成卡顿；
  - 严禁在异步静默事件（如 `handleSilentGpsEndedEvent`）中重绘整页 DOM，保留 `#survey-screen-box .sv-gps-txt` 原地文本更新契约；
  - 保留冷启动 `268ms` 级快开与毫秒级 `FastSearchIndex v3` 零锁搜索路径。

---

## 4. 图标体系规范

- 全站核心功能图标（底部导航、搜索/扫码/连扫/尾号/任务、详情拨号/导航/拍照/复制/编辑、设置 6 大分类卡、表箱建档工具栏）**100% 统一为内联 `<svg><symbol>` 1.75px 工业线框图标**，自动继承 `currentColor`，随浅色/深色/高对比无缝切换。
- 用户自定义快捷标签（如工具预警、防扑空短语、现场便签）保留用户自由输入的文字与符号不受限制。

---

## 5. 核心页面布局与单手交互契约

### 5.1 首页查询（`#view-query`）
- **单行精简顶栏**：移除冗余营销语「每一户，一搜即达。」，将当前数据库名称与记录数合并为顶栏紧凑胶囊；保留上滑自动收起机制（`#topbar-wrap` / `#query-chrome` / `#compact-bar`），收起条去重不再放重复扫码键。
- **底部拇指扫码坞（`#thumb-scan-dock`）**：吸底于 `.bottom-nav` 正上方，仅在【查询】页显示，聚焦搜索框弹起系统输入法时自动临时隐藏；固定 4 键：`扫码查询（主色实心）` + `连扫` + `尾号` + `任务`。「附近表箱雷达」收进【小工具】置顶卡片与【数据】页。
- **工程数据格列表卡（`.record-card`）**：去除左侧 39px 装饰头像 `.avatar`；右上「复制户号」改为 Flex 弹性排列绝不撞名；中间以 2 行工程数据格对齐「户号」与「电表（尾号高亮）」；底行左侧手机号、右侧大热区单手「拨号」键。

### 5.2 用户详情页（`#detail`）
- 顶部栏：`返回` + `用户详情` + `修改` + `星标` + `⋯`。
- 核心信息卡：户名大号粗体 + 状态/电压/分类徽章；等宽数据行（户号、电表资产号尾号高亮、浅蓝高亮锚点带「箱内位置 + 同箱 N 块 ›」、表箱资产号、联系电话）；紧凑 GPS 坐标卡（含精度徽章/微调按钮/静态地图）；本地备注与表箱共享档案。
- **底部拇指单手栏**：升级为 `拨号`（有号时主色实心）+ `导航` + `拍照` + `复制 ▾`（轻点弹起 `#detail-copy-menu`，保留原 `#copy-brief`、`#copy-verify-summary`、`#copy-all` 一键复制）。

### 5.3 表箱建档（`#view-survey`）与主库同箱宫格（`renderBoxGrid`）
- **建档顶栏与 3 行极简顶卡**：「扫箱码」提至顶栏右上角；顶卡压成 3 行（`表箱编号 + 规格折叠` / `GPS 精度条 + 微调与导航` / `可折叠现场便签`），让核心宫格跃升至首屏上半区。
- **底部吸底条**：左置完成度小胶囊（`定位 / 近景 / 街道`），右置「连扫电表」+「下一箱 ›」拇指双键；双图留证卡（表箱近景 + 街道远景）与吸底连拍引导条保持在宫格下方。
- **宫格语义铁律**（自下而上，`1-1` 在左下，非整倍用 `.sv-cell-spacer` 补位）：
  - 绿实线（`#16A34A` / `#22C55E`）= 已扫 / 已匹配电表；
  - 橙虚线（`#D97706` / `#F59E0B`）= 漏扫 / 待匹配电表；
  - 工业深蓝 / 晴空蓝实线（`#1A4E8A` / `#58A6FF`）= 当前目标高亮表位；
  - 琥珀警告底 = 同坐标冲突警示。
- **统一可编辑标签组**：全 App 所有可编辑标签继续 100% 复用 `.ts-jchip` / `.ts-jchip-group` + `bindJiggleChipGroup()`（长按 420ms 跷跷板摇晃 + 右上红 `×` 删除）。

### 5.4 弹窗层级与返回栈铁律
- `.detail-overlay`: `z-index: 20`
- 溢出菜单 / 照片大图（`.detail-more-menu`, `.detail-copy-menu`, `.qr-overlay`）: `z-index: 45`
- `#advanced-modal`: `z-index: 60`
- 普通业务弹窗（`.modal-backdrop`）: `z-index: 70`
- 新手引导（`#onboarding-modal`）: `z-index: 90`
- 全局确认/输入弹窗（`#confirm-modal`, `#input-modal`）: **`z-index: 95`**
- 全局提示（`#toast`）: **`z-index: 100`**；Sonner 叠层提示 `.ts-toast-stack`: `z-index: 9999`
- `window.handleBack` 优先拦截栈序严禁颠倒。
