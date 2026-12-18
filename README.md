# 国网电能表本地快速查询软件（电能表速查）

> 面向一线电力外勤、网格抄核与台账核对人员的 **纯本地、100% 离线 Android 查表、扫码与表箱定位工具**（包名 `cn.tongshi.lookup`，兼容 Android 8.0+ / API 26–34，无网络权限，零广告与云端依赖）。
>
> 最新版本：**v2.13.0**（`versionCode 20`） · [前往 Releases 下载 APK](https://github.com/qqpeoij/StateGrid-Meter-Lookup/releases) · [查看完整版本演进](CHANGELOG.md)

---

## 一、设计缘起与外勤场景闭环

本软件最初源自一线供电台区实操痛点（早期“铜石速查 1.0”即在单表 **33,866 条**真实低压台账与 **Xiaomi 14** 实机上反复压测打磨），围绕基层外勤的完整工作流持续演进至 **v2.13.0**：

0. **适配老年人手机系统“大字体”（2.13.0 新增）**：WebView 锁定 `setTextZoom(100)` 并隔离系统 `fontScale`，避免系统字号与 App 档位叠加撑爆排版；首次启动自动感知系统字号并推荐档位；设置页升级为 **小号 / 标准 / 偏大 / 大字号 / 超大** 5 档。

1. **微信收表即导即用**：供电所微信/QQ 群发来 `.xlsx` / `.csv` 台账后，直接点“用其他应用打开 -> 电能表速查”即可离线流式建库，并按历史库隔离管理、支持旧库本地备注一键迁移。
2. **现场切微信 / 锁屏不断档**：在户主详情或表箱宫格核对时，切去微信回复消息或手机自动息屏后返回默认 **保留当前查询页**（仍保持“冷启动 / 划掉重开回到空首页”）；也可在设置页随时关闭回退旧版逻辑。
3. **微信电表照片直接传码识别**：相册或微信打开电表条码照片，可直接通过系统“分享 / 用其他应用打开 -> 电能表速查”跳过首页直达识码；若照片条码位数与当前库常规资产号不同，自动弹出“按此码查询”兜底确认。
4. **户外高穿透三引擎扫码音效与通道选择（2.12.0 重构强化）**：针对部分 Android 14 / Xiaomi 机型功放唤醒导致的短音截断静音问题，全面升级为 **预加载 `SoundPool` + `AudioTrack(MODE_STREAM)` + `ToneGenerator` 三引擎** 与 450ms 富谐波双响 `.wav`，绑定硬件音量键直调对应通道，支持 **“媒体音量 / 闹钟强提醒（静音与蓝牙时也可外放）”** 切换及设置页实时试听诊断。
5. **户内定位 + 整箱清单汇报**：同表箱按 `行 / 列` 二维宫格自动亮显目标电表与重位坐标冲突，并支持 **“复制清单”** 按序导出整箱台账文本，方便巡检打卡与微信群汇报。

---

## 二、核心功能一览

* **多维极速搜索 & 多电话直拨**
  * 支持户号、户名、电表资产号、表箱资产号精确/模糊检索及 **空格分词多关键词** 组合查找（如 `示例东一变 张`）；可选开启默认搜索匹配全部 CSV/Excel 列并高亮命中徽章。
  * 卡片支持 **一键复制户号**；自动从 `/`、换行、空格混填的电话单元格中拆解多个有效号码，外呼返回详情页自动弹出柔和备注提醒。
* **全字段动态高级筛选**
  * 自动读取导入台账全部表头列动态构建条件，支持 `包含 / 不包含 / 等于 / 不等于 / 为空 / 不为空`、聚焦或输入单字实时联想候选值与条数、单条件多值勾选、实时预览命中总数、保存常用方案、快筛 `有本地备注 / 缺手机号` 以及导出筛选子集 CSV。
* **Excel `.xlsx` & 大 CSV 纯离线流式导入**
  * 纯 Java 标准库流式解析大体积 CSV（UTF-8 / UTF-8 BOM / GB18030 / GBK / UTF-16）与 `.xlsx`（`ZipFile` 按条目按需解压，支持多工作表工作簿弹窗自选 Sheet 与 `date1904` 日期制式）。
* **户外强化扫码（单次 & 连续批量核对）**
  * 内置 `ZXing Core 3.5.3` + 本地条码带定位器（`BarcodeLocator`）+ 按当前库动态生成的资产号长度规则（`ScanRules`），针对电表/表箱一维码与二维码、相册横图与紧裁图专项增强；支持点屏对焦环、双指与滑条变焦、补光灯高亮状态指示。
  * **连续扫码核对**：实时去重、末位撤销、点击清单逐条剔除误码、相册多码图片一键全收、命中表箱快捷跳宫格，支持导出带“未匹配条码”尾行的核对 CSV。
  * **声 / 震 / 光户外三重反馈（2.12.0 升级）**：预加载 `SoundPool` + `AudioTrack(MODE_STREAM)` + `ToneGenerator` 三层发声兜底，纯代码生成 44.1kHz 含 50ms 功放唤醒及 135ms 尾音保护的富谐波 `.wav`（成功`嘀-哒` / 重码低沉`噔-噔`），支持 **`媒体音量 / 闹钟强提醒(外放)`** 通道切换、**`户外洪亮 / 标准清晰`** 与设置页实时试听诊断；`VIBRATE` 脉冲震动与取景框 `260ms` 脉冲闪框。
* **台账体检、最近分组与设置页（长辈关怀）**
  * “最近”页按 **今天 / 昨天 / 更早** 自动分组归档（2.11.0）；“数据”页内置独立表箱、缺手机号、缺位置、坐标冲突与 Top 15 台区直达看板。
  * 底部 5 栏导航（`查询 / 最近 / 数据 / 赞赏 / 设置`），设置页内置 **5 档字体缩放**（`小号 / 标准 / 偏大 / 大字号 / 超大` + 实时预览卡，已隔离系统大字体叠加）、夜间深色模式、防重冷却调节与一键清理临时缓存。

---

## 三、界面与实机截图展示（关键信息已脱敏打码）

### 1. 最新版本界面导览（v2.13.0 脱敏演示数据）

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/screenshots/01-home-query.png" alt="首页查表与扫码入口" width="210"/><br/>
      <b>首页查表与扫码入口</b>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/02-advanced-suggest.png" alt="全字段高级筛选与单字联想" width="210"/><br/>
      <b>高级筛选与单字联想</b>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/03-box-grid.png" alt="表箱二维宫格与整箱复制" width="210"/><br/>
      <b>表箱宫格与复制清单（2.11）</b>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/04-detail-notes-phones.png" alt="详情页多号码直拨与本地备注" width="210"/><br/>
      <b>详情多号码直拨与备注</b>
    </td>
  </tr>
  <tr>
    <td align="center" width="25%">
      <img src="docs/screenshots/05-data-diagnostics.png" alt="数据页台账体检与台区直达" width="210"/><br/>
      <b>台账体检与台区分布</b>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/06-settings-elder.png" alt="设置页长辈超大字号实时预览" width="210"/><br/>
      <b>设置页与长辈超大字号</b>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/07-dark-mode.png" alt="夜间深色模式与户外提示音" width="210"/><br/>
      <b>夜间深色与户外提示音</b>
    </td>
    <td align="center" width="25%">
      <br/>更多功能与版本演进<br/>请查看 <a href="CHANGELOG.md">CHANGELOG.md</a>
    </td>
  </tr>
</table>

### 2. 真实 21 字段台账实机运行效果（v2.7.0 · 关键个人信息已打码）

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/screenshots/00-user-v270-redacted.png" alt="v2.7.0 高级筛选全流程实拍（已打码）" width="380"/><br/>
      <b>动态 21 字段条件组合与结果内二次搜索（实机已打码）</b>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/00c-user-filter-redacted.png" alt="多条件高级筛选弹窗（已打码）" width="200"/><br/>
      <b>多条件高级筛选卡片</b>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/00b-user-mobile-redacted.png" alt="筛选结果列表实拍（已打码）" width="200"/><br/>
      <b>筛选结果列表与快捷拨号</b>
    </td>
  </tr>
</table>

---

## 四、表格导入格式与防精度丢失必读

* **支持格式**：`.xlsx`（Office Open XML）与 `.csv`（逗号、分号或制表符分隔，自动识别 UTF-8 / GB18030 / GBK / UTF-16 编码）。
* **核心必填列**（自动匹配常见别名）：`户号`（`custNo`）、`户名`（`custName`）、`资产号` / `电能表资产号`（`assetNo`）。
* **推荐可选列**：`表箱资产号`、`行`、`列`、`台区`、`标准台区名称`、`台区编号`、`地址`、`手机号` / `联系电话` 等（其余所有辅助列全部原文保留并支持筛选）。
* ⚠️ **Excel / CSV 22 位编号防丢精度必读**：
  1. 电网表计资产号与表箱资产号常为 **22 位超长数字**，Excel 默认按双精度浮点解析只会保留前 15 位并抹除末 7 位（`3.73E+21`）。
  2. 在 Excel 导出前，务必先把相关列单元格格式设为 **文本（`@`）**，或从业务系统直接导出原始 `.csv` / `.xlsx`，**不要用 Excel 双击打开 `.csv` 后再直接点击“保存”**。
  3. 本软件内置防损校验：一旦检测到资产号/户号含科学计数法文本（如 `3.73E+21`）会立即中断并报错提示，防止脏数据覆写正确台账。

---

## 五、本地构建与安全隐私承诺

* **构建环境**：JDK 17、Android SDK 34（`minSdk 26`，`targetSdk 34`）、Gradle 8.7 / AGP 8.5.2（零云端 SDK；唯一第三方依赖为 `com.google.zxing:core:3.5.3` Apache-2.0）。
* **最小权限声明**：
  * `android.permission.CAMERA`：仅用于本机相机扫描识别，图片帧不落盘、不上网；
  * `android.permission.VIBRATE`：户外扫码震动反馈；
  * `android.permission.WRITE_EXTERNAL_STORAGE`（仅 `maxSdkVersion="28"`）：供 Android 8/9 保存赞赏收款码到本地相册；
  * **零网络权限（未声明 `INTERNET`）**，显式关闭 `android:allowBackup="false"` 与系统网页远程加载。
* **开源边界**：仓库不包含任何签名私钥（`.jks` / `release.properties`）或真实用电客户台账；内置 `app/src/main/assets/seed.csv` 与 `docs/screenshots/01–07` 均为虚构脱敏数据。
