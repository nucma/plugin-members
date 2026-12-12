# 更新日志

## 0.0.47（2026-12-12）· 彻底修好工作证金箔保存不生效

- 【中】修复后台选「关闭」后公开配置仍返回旧值：插件运行时读取的是 ConfigMap `plugin-members-configmap`，原保存逻辑只写了 Setting 资源，ConfigMap 从未更新。现在保存时两层都写，后台与前台同时生效。
- 【小】金箔设置页读取改为优先读 ConfigMap 的实际生效值；保存后轮询公开配置最多 8 次 × 400ms，避免 Halo 缓存异步刷新造成误报「已保存但未生效」。
- 【小】`settings.yaml` 的 display 组两个金箔字段补上选项与说明，「前台展示」页也能直接改，与独立设置页读写同一份值。

规则与主题仓库一致：`0.MINOR.PATCH`，**大** → 升 `MINOR` 归零 `PATCH`，**中 / 小** → 升 `PATCH`，级别写在条目标题里。

---

## 0.0.46（2026-12-10）· 修复工作证金箔设置保存失败

- 【小】修复「成员 → 工作证金箔」保存报 `No static resource ... /PluginMembers/setting`：该路径只有 GET 映射，写入改走核心 Setting 资源 `PUT /api/v1alpha1/settings/plugin-members-settings`。
- 【小】保存失败提示改为显示后端具体错误，不再只显示「请稍后重试」。

## [0.0.45] - 2026-12-09

*影响面：新增「成员 → 工作证金箔」独立设置页（电脑/手机两档播放方式）+ 匿名只读 `/config` 接口供前台主题读取；Setting 的 display 组新增两个字段（`if: false` 隐藏，仅作存储）。既有成员字段、接口契约、审核流程一律不动，不需要配置迁移。主题需 `theme-nucma` ≥ 本批次对应版本才读得到新配置。*

### 新增（中）· 工作证金箔独立设置页

- `ui/src/views/MemberBadgeFoil.vue`：成员页顶部新按钮「工作证金箔」进入，独立页设置电脑/手机两档（视频 / Canvas / 关闭）；UI 沿用成员管理页的 `VPageHeader` / `VCard` / `ListFilterSelect`，右上角「返回成员管理」+「保存设置」。保存走 `/apis/api.console.halo.run/v1alpha1/plugins/PluginMembers/setting` 的 GET→改 field.value→PUT。
- 设置项在 Setting 的 `display` 组以 `if: false` 保留字段定义供配置存储，不在「设置 → 前台展示」里显示，避免两处配置打架。
- 系统「减少动效」时主题端始终按关闭处理；手机端弱网/低核设备即使选视频也会自动降为 Canvas（判定逻辑在主题 `members.js`）。

### 新增（中）· 匿名只读 config 接口

- `MemberPublicEndpoint` 新增 `GET /apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/config`，返回 `{"display":{"badgeFoilDesktop":"video","badgeFoilMobile":"canvas"}}`，仅暴露金箔播放方式，不含任何成员隐私或审核字段。
- `SettingConfigMember.DisplayGroupConfig` / `BasicConfig` 新增 `badgeFoilDesktop` / `badgeFoilMobile` 两字段，`SettingConfigMemberImpl.merge` 做映射；值为 null 时接口回退默认（电脑 video / 手机 canvas）。

### 修复

- 无。本轮不改动既有行为。

## [0.0.45] - 2026-11-17

*影响面：本轮是 `0.0.35`～`0.0.45` 在 `cqxql` 上的连续迭代，改动高度互相依赖（分析触发口径 → 落盘缓存 → 学校字典 → 手动名单 → 前台关系网），合并成一条记录。新增三个 ConfigMap（`plugin-members-affinity-cache` / `plugin-members-school-dict` / `plugin-members-manual-links`）与两个匿名只读接口（`manual-links` GET、`resolve-qq` POST）；既有成员的字段、接口契约、请求体一律不动，**不需要配置迁移**。主题需 `theme-nucma` **0.2.0** 才读得到新字段（旧主题忽略多余字段即可，不会报错）。*

### 新增（大）· 关系网改成「审批后算一次 + 落盘」

- **不再有 30 分钟内存 TTL**。旧写法等于「谁来看就谁触发一次大模型」：缓存一过期的第一个访客就把模型叫起来，人越多调得越勤，算力和账单跟着访问量走。现在口径是**每增加一个成员分析一次，不做实时分析**：成员审批通过（`ReviewMemberEvent`）后防抖 10 分钟跑一轮，批量导入 / 连批通过合并成一轮；结果落进 ConfigMap `plugin-members-affinity-cache`，访客打开关系网只读这份快照，读一次不产生任何模型调用。
- **同一签名算过就不再算**：签名 = 学校集合 + 分析维度 + 条数上限。点开页面一百次也只算一次；前台发现学校集合变了，只在后台延迟 3 秒补算，本次请求仍返回旧快照，不阻塞访客。
- **失败不写缓存、带 10 分钟冷却**：模型没配（`DefaultModelNotConfiguredException`）或调用超时（30s）时不覆盖上一份结果，冷却期内不再自动重算，避免刷页面把模型打成节流。
- **唯一触发点**收在 `AffinityRefresher`；`SchoolAffinityService` 只保留「问模型 + 解析」的纯函数职责。
- **关联边按《成员关系网-关系规范》§四 出字段**：新增 `layer`（结构 / 地缘 / 合作 / 组织）、`category`、`verified`（是否人工核实）、`evidence`（依据）、`points`（共同点标签）。旧主题只读 `a / b / strength / category / reason`，多出来的字段忽略即可，不会渲染失败。
- **地缘判断只认字典，不认模型临场猜**：给模型的学校摘要来自学校字典（`省 市 区县`），区县为空则该校不参与地缘层（规范 §三）；模型回中文关系名或旧键时按白名单收敛成规范英文键，认不出就丢弃，不兜底成别的类型。
- **组织型成员不吃 AI**：「校墙联 / 联盟 / 总会 / 联合会」这类隶属关系一律只认后台手动名单，避免模型把「旗下成员 / 加盟」判成合作或地缘。

### 新增（大）· 申请加入成员：二维码/链接一步识别 QQ

- **表单按「① 二维码 / 链接 → ② 学校全称 → ③ 账号名称 → ④ QQ号 → ⑤ 分组 → ⑥ 验证码」重排**，前两步就能把号填好，不必先猜「要不要先填号码」。
- **传二维码或贴链接即自动识别 QQ 号并静默填入**，不弹成功提示、不显示头像预览；只有识别不出来时才在链接框下出一行红字，否则用户不知道没识别成功。
- **整段粘贴自动收敛成链接**：用户常常整段复制「点击链接加我为QQ好友：\nhttps://qm.qq.com/q/xxxx」，`extractQqLink()` 只留链接本身，中文、换行、行尾标点全部丢弃；没写协议的补 `https://`、`http://` 统一升到 `https://`（后端 `QqLinkUtils` 只认 https）。三层兜底：`paste` 事件后清洗、`change`/`blur` 再清洗一次（中键 / 长按粘贴也覆盖）、提交前用同一函数提取一次——**入库的 `qqFriendLink` 任何情况下都不带中文**，提不出链接就当空值提交（该字段本就选填）。
- 新增匿名接口 `POST /apis/api.member.plugin.halo.run/v1alpha1/membersubmits/-/resolve-qq`：跟一次 `qm.qq.com` 跳转，从落地页取 `var rawuin`，返回 `{qq, avatar}`。白名单只放 `qm.qq.com`、最多跟两跳且每跳重校验主机、5 秒超时、512KB 上限；token 失效或上游超时统一按「没认出、请手填」返回，不报 500 让用户以为申请坏了。
- `roleTemplate.yaml` 补 `membersubmits/resolve-qq` 的匿名 `create` 权限——不加这条，前端调用会被 302 弹回登录页（实测踩过）。
- **二维码解码补两档**：新增「非白二值化 + 色度二值化」，你给的浅紫/浅蓝圆点码原来解不出（报「未识别到二维码内容」），现在能解出 `https://qm.qq.com/q/uncxusv03Y` 并一路填出号码。

### 新增（中）· 学校字典：后台补全再落盘

- 新增 `SchoolDictService`（依赖 AI Foundation，缺失时不注册实现、调用方经 `ObjectProvider` 回落主题内置字典）、`AiSchoolDictService`、`SchoolDictStore`（ConfigMap `plugin-members-school-dict`）、`SchoolDictRefresher`（与关联分析共用同一轮 10 分钟防抖，先补字典再算关联）。
- 成员手填的校名千奇百怪（「重庆南开」/「重庆市南开中学校」/「南开中学」），查找走规范化：去空白与间隔号、去「重庆市 / 重庆」头、去「学校」尾，再命中别名表；**规范化只用于索引，写回与展示一律用规范名**。
- **不做模糊匹配**：「育才」这类字头会把龙水湖育才和育才中学并成一所，错一次就是一条假关系。
- 为什么要挪到后台：字典硬编码在主题里时，每加一所学校就得改一次主题、重新发包；现在新成员审批通过 → 防抖 → 只查字典里缺的那几所 → 落盘，主题只读结果。

### 新增（中）· 后台「成员 → 关联配置」页

- 成员管理页头新增「关联配置」入口（与「认证标识」同款跳转，只对有 manage 权限的人显示），新页面 `views/ManualLinks.vue`：点「添加关联」加一行，每行两个成员下拉（谁 · 和谁，可输入校名）+ 强度（弱 / 中 / 强三档色点）+ 说明，保存即全量覆盖写 ConfigMap `plugin-members-manual-links`（`{a,b,strength,note}`）。
- 和 AI 缓存**分开存**：AI 那份会被成员变化触发重算，手动配置只由管理员显式读写，永远不会被覆盖。手动关系**不占**「最多连线数」额度、不受主题阈值过滤，前台始终显示，说明文案（`note`）会出现在关系卡上。
- 接口 `GET/POST /plugins/PluginMembers/manual-links`：GET 匿名可读（前台要用），POST 必须登录，与 `school-affinity/refresh` 同一套拦截口径。

### 新增（中）· 成员卡右上角认证呼吸灯

- 后台成员管理每张卡右上角一枚 7px 小灯：认证过 = 金 / 绿呼吸，未认证 = 低调灰点，**不占行、不参与排序**，只作「这个人认证了没有」的视觉提示。
- 颜色由新 composable `use-verified-display.ts` 统一给出（`gold` / `green` / `null` 三态），跟着「认证标识」开关与逐成员 `spec.verified` / `spec.verifiedStyle` 走，与前台徽标同一口径。
- 顺手删掉 `MemberBadge.vue` 里那条通用子选择器 `> :not(...) { position: relative }`——它把绝对定位的灯挤到左侧还占了一整行。

### 新增（中）· 成员下拉与关联强度下拉重写

- `MemberCombo.vue` 重写：选项同时保留 `name / school / schoolAlias / keywords`，搜索匹配成员名 + 学校全称 + 别名（修「搜第八中学搜不到」）；弹层 Teleport 到 `body` 并改 `fixed` 定位，不再被表格 `overflow` 裁掉；支持 ↑↓ / Enter / Esc。
- 新增 `StrengthSelect.vue`：彩色圆点 + 当前项勾选的自定义强度下拉，替掉原生 select。

### 新增（小）· 入驻成功邮件附「工作证分享图」入口

- 审核通过邮件新增 `badgeUrl`（`?badge=<成员ID>&share=1`，落地即打开本人工作证并自动出分享图）与 `joinedAt`（优先 `spec.joinedAt`，没有就用创建时间，按北京时区取日期）；正文加一张红底工作证卡 + 「点击获取工作证分享图 / 查看成员页面」两个按钮。
- 同时去掉正文里那行「审核说明」——通过邮件里它恒为空，占位反而显得像漏填。`notification.yaml` 的 `ReasonData` 补 `badgeUrl` 字段声明。

### 修复（中）· 「重新分析」不再把「没跑通」显示成「已完成」

- 「关联配置」页顶部新增 ⟳ 重新分析（`POST /plugins/PluginMembers/school-affinity/refresh`，仅登录可用）。原来 AI 未配默认模型时 `onErrorResume` 保留旧缓存且 `reason=null`，按钮会把「这轮没跑通」显示成「已完成」；现在 `refresh` 按 `links == null ? reasonOf() : (coolingDown ? "ai-failed" : null)` 返回，前端按 `ai-failed` / `pending` / `ai-unavailable` 分别提示。

### 改动（中）· MCP 的 `analyze_school_affinity` 改为只读快照

- 工具语义从「现场分析」改成「读后台已算好的快照」，描述、显示名、`schools` 参数说明一起改（传 `schools` 只做过滤，不再触发分析）。顺手补上 `refresh` / 字典刷新的依据，三枚统计与关联工具的返回结构在 `MemberMcpToolProviderTest` 里同步更新。

### 说明

- 版本线：`cqxql` 上 `0.0.35` → `0.0.45` 连续迭代后合并成本条；`main` 线仍在 `0.0.18`，合 `main` 时按发版口径重定号，本仓 `build.gradle` / `plugin.yaml` / `ui/package.json` 三处已同步 **`0.0.45`**。
- 设置文案与默认值一并按这一版关系网口径改写：「启用学校关联分析」help 讲清两个来源（AI + 手动名单）与「审批后约十分钟跑一次」，分析维度改名（地缘 / 组织关联）并补「校墙联只认手动」，「最多连线数」默认 12 → **20**（只卡 AI 边，手动不占额度），「已认证」开关 help 补呼吸灯读法。
- 与 `theme-nucma` **0.2.0** 同批。插件先升、主题后升没问题：旧主题忽略 `layer / verified / evidence / points` 与 `schools[]`。

---

## [0.0.34] - 2026-11-14

*影响面：新增一个可选设置项「『已认证』标识模板」与一个可空字段 `spec.verifiedStyle`，只决定徽标渲染成绿款还是黑金款；接口契约、请求体、既有数据一律不动。主题需 0.1.25+ 才会读这个值，旧主题无感（照旧绿款）。*

### 新增（中）

- **「已认证」徽标的黑金模板**。沿用成员工作证黑金版（404 工牌 `.idcard.is-gold`）的同一套配色，不另起一套金：炭黑渐变卡面 + 金箔字 `#eccb8b`，前面一枚带光的金色小点（对应工牌黑金版 `.badge-status.is-vip` 的状态灯）。徽标只做「底色 + 字 + 状态点」，镶金边与镜面高光试过一版，在 20px 的小药丸上读成贴纸和脏杠，2026-11-15 已撤。默认款 `classic`（绿色胶囊）保持原样。
- **全局默认模板**（设置 → 前台展示 → 「『已认证』标识模板」，默认「默认款（绿色）」），紧跟在显示开关下面。finder 新增 `memberFinder.verifiedStyle()`，只会返回 `classic` / `gold` —— 非法值、空值一律收敛成 `classic`，避免主题拿去拼 class 时拼出野值、徽标变成一段没样式的字。
- **后台「成员 → 认证标识」新增「模板」列**，位置就在「分组」和「认证标识」开关之间。逐行下拉三选一：`跟随默认（当前：默认款 / 黑金款）` / `默认款（绿色）` / `黑金款`，选「跟随默认」即摘下 `spec.verifiedStyle` 回落到 `null`。旁边原有的显示开关不动，两列各管一件事。
  - 下拉用 Halo 自己的 `VDropdown` + `VDropdownItem`，不是原生 `<select>`：原生 select 的展开面板由系统绘制（方角、系统蓝高亮），在控制台里非常突兀且无法改样式。
- 三级取值与显示状态完全对称：`spec.verifiedStyle` 非空听成员的 → 空则跟全局默认模板 → 全局没配就是 `classic`。
- 缓存失效指纹再加一维 `verifiedStyle`：模板同样是「可见状态」，不改这一维的话改完模板前台最长 5 分钟才换色。
- 「已单独设置」标签与页头统计改为「显示状态**或**模板任一非空」都算，避免只换了模板的成员看起来像没设过。

### 新增（中）· 成员长按拖动排序

*影响面：再开一个可空字段 `spec.sortOrder`（分组内下标）。历史数据全是 `null`，升级后前台顺序与升级前完全一致；只有管理员真的拖过一次，那个分组才改走手动顺序。*

- **后台「成员管理」长按卡片即可拖动排序，前台跟着变**。排序下拉新增并默认选中「手动顺序」，只有这一档允许拖动（切到创建时间／名称就锁住：那是服务端算出来的顺序，拖完下一次刷新就被排回去，看起来像「没拖动成功」）。批量选择模式下同样锁住。
  - 交互是**按住不动约 0.26 秒**才起拖（`delay: 260` + `touchStartThreshold: 6`）：按住期间只要移动超过 6px 就取消本次拖动，于是「点卡片开编辑框」和「拖卡片排序」互不干扰，不需要额外的拖拽手柄，也不动 `MemberBadge` 已有的整卡可点。
  - 拖起时卡片描蓝边＋投影，落点位置留一格虚线灰占位；松手后串行写库并提示「顺序已保存，前台同步显示」，失败会把没写进去的成员名列出来并重拉列表。松手补发的那一次 click 会被 300ms 锁拦掉，不会在排完序后弹开编辑框。
- **序号只在分组内比较**（`spec.sortOrder` 存的是「在本组里的下标」）。跨组拖动会顺手改掉 `groupName`，等于把成员挪走，属于另一件事，这里明确不允许，所以拖动只在单个分组容器内生效。
- 落库只补写**位置真的变了**的成员：拖一次通常只写 2～3 条 PATCH，不会整组重写。中途新增、序号还是空的成员会一起被补上下标，因此不会出现两个同号。
- 排序规则收在一处：`MemberFinderImpl.compareMemberOrder` 先比 `sortOrder`（空值排最后），同号或都为空时继续走原有的「加入时间 → 名称 → 资源名」，保证是全序、刷新前后稳定。`MemberQueryService` 新增 `sortOrder-asc` 走同一套规则，后台列表与前台 finder 不会各排各的。
  - **没有复用已废弃的 `priority`**：那个字段历史数据里存着 0/1/99 之类的杂值，直接接管会让升级瞬间前台大乱序；新开的 `sortOrder` 可空，读不到就是没排过序。
- 缓存失效指纹再加一维 `sortOrder`：拖动改的就是顺序，而顺序就是前台的可见状态，不并进指纹的话排完序前台照旧（最长 5 分钟）。
- 拖动库用 `vue-draggable-plus`（package.json 里本来就有，未新增依赖），排序下拉沿用页面原有的 `ListFilterSelect`，只是多了一项「手动顺序」并设为默认。

### 说明

- 主题侧必须先探版本再调：`pluginFinder.available('PluginMembers', '>=0.0.34') ? ... memberFinder.verifiedStyle() ... : 'classic'`。已在 `theme-nucma` 0.1.25 的 `templates/modules/cards.html` 按 `th:block th:with` 接好（`th:with` 优先级低于 `th:if`，写在同一个标签上会取不到变量，必须包一层）。
- 默认款与黑金款只是换了 CSS class（`member-status-badge--verified-gold`），DOM 结构与文案不变，i18n 不用加词条。
- 暗色主题单独调过底色与描边：炭黑徽标挂在暗色卡面上会糊成一块，暗色下把卡面提亮一档，描边同步压暗，不做亮金框。
- 与 `theme-nucma` 0.1.25 同批。插件先升、主题后升没问题：旧主题不读模板，照旧绿款。

---

## [0.0.33] - 2026-11-14

*影响面：新增一个可选设置项「显示『已认证』标识」（默认开）与一个可空字段 `spec.verified`，只决定主题渲染时要不要输出那枚徽标；接口契约、请求体、既有数据一律不动。主题需 0.1.24+ 才会读这两个值，旧主题无感。*

### 新增（中）

- **「已认证」徽标开关**（设置 → 前台展示 → 显示「已认证」标识，默认开）。成员一多，每张成员卡旁边都挂一枚绿色「已认证」会显得杂乱，现在可以整体关掉。关掉后卡片只剩「名称 + 学校」两行，「待补全」徽标与卡片其它内容不受影响。
- 新增 finder 方法 `memberFinder.showVerifiedBadge()`（返回 `Boolean`），供主题模板读取；设置未配置时按 `true`（显示）处理，保证老站点升级前后长相不变。
- 设置项落在既有的 `display`（前台展示）分组，和「成员卡显示学校」「卡片每行列数」放在一起；`DisplayGroupConfig` 新增 `showVerifiedBadge` 字段，`BasicConfig` 侧用 `effectiveShowVerifiedBadge()` 收敛（`null` → `true`）。
- **逐成员覆盖 `spec.verified`**（`Boolean`，可空）。全局开关只能一刀切，实际场景里常要给少数重点成员单独亮出来、或把个别成员的徽标压掉，所以加了三级取值：`true` 一定显示 / `false` 一定不显示 / `null` 跟随全局默认。用 `Boolean` 而非 `boolean` 是为了不破坏既有数据 —— 升级前所有成员都是 `null`，前台长相不变；若用基本类型会被自动填成 `false`，等于升级即全部隐藏。
- **后台新增「成员 → 认证标识」统一设置页**（成员管理页右上角按钮进入，路由 `/members/verified`）。一屏列出全部**已通过**成员（待审的不渲染卡片，列出来只会干扰判断），带搜索框（成员名称 / 学校 / QQ / 分组）、逐行开关、以及「全部显示 / 全部不显示」批量操作（只作用于当前筛选结果，逐个串行写入，失败会列出前几个）。单设过的成员右侧多一个「跟随默认」按钮，点一下回落到 `null`。写入后就地改本地缓存并触发成员视图失效，不整页重拉。
- 成员列表缓存失效指纹扩容：`visibleFingerprint` 原本只比 `status|groupName`，现在加进「有没有 QQ 链接」和「徽标三态」两个维度 —— 否则在后台改了徽标，前台最长 5 分钟还挂着旧样子。

### 说明

- **主题侧必须先探版本再调**：`pluginFinder.available('PluginMembers', '>=0.0.33') ? memberFinder.showVerifiedBadge() : true`。老插件没有这个 finder 方法，直接调会让整页渲染失败。已在 `theme-nucma` 0.1.24 的 `templates/modules/cards.html` 按这个写法接好，同时按「成员设过听成员的、没设过跟全局」三级取渲染。
- 本地实测（4 位已审核成员）：开关打开 → 4 张卡 4 枚徽标；关掉 → 4 张卡 0 枚徽标，**1 秒内前台生效**（Halo 的插件设置变更即时下发，不用重启插件）。
- 三级取值本地 A/B（`_verified-ab.mjs`）：①默认开无覆盖 → 4/4；②该成员设 `false` → 4/3；③全局默认改 `false` → 4/0；④全局关 + 该成员强制 `true` → 4/1；⑤还原 → 4/4。
- 后台设置页实拍校验：`/console/members/verified`，4 行 4 个开关，四位成员（南开万能墙、八中万能墙、重庆校墙联、一中万能墙）齐全。
- 与 `theme-nucma` 0.1.24 同批。插件先升、主题后升也没问题：旧主题不读这个开关，照旧显示徽标。
- `spec.verified` 通过 **JSON Patch** 写入，`remove /spec/verified` 对不存在该字段的对象会 500（`JsonPatchException: no such path in target JSON document`），还原成「跟随默认」前需先看现状。


---

## [0.0.32] - 2026-11-14

*影响面：只改「成员列表缓存什么时候失效」，接口契约、数据库字段、设置项一律未动；前台渲染逻辑没改。修的是「后台已有链接、前台还显示补全链接」这个最长 5 分钟的空窗。*

### 修复（小）

- **补全链接后前台仍显示「补全链接」**。前台成员卡走 `memberFinder.listApprovedMembers()` / `listApprovedMemberList()`，两条路都把结果缓存在插件内存里（`member:approved:all` / `:flat`，TTL **5 分钟**）。而缓存失效指纹原本只比两个字段：
  ```java
  return spec.getStatus() + "|" + spec.getGroupName();
  ```
  补全链接只改 `spec.qqFriendLink`，状态与分组都不动 ⇒ 指纹不变 ⇒ 缓存不清 ⇒ 前台继续拿「链接为空」的旧对象渲染，卡片落在 `cards.html` 的未补全分支（`member.spec.qq` 有值，于是「补全链接」胶囊照常出现）。后台读的是资源本体、直连库，所以立刻有链接 —— 两边对不上。
- **改法一 · 认领写完立刻清缓存**（`MemberClaimEndpoint`）：自助认领（`claimByQq`，含自动通过 / 转待审两条分支）与一次性 token 认领（`claimByToken`）在 `client.update` 之后统一 `memberFinder.evictCache()`，和 withdraw 那几个接口一致，让「同一秒刷新就能看到」。
- **改法二 · 把链接并入失效指纹**（`MemberFinderImpl.visibleFingerprint`）：指纹变成 `status|groupName|有没有链接`。这样连不经过插件 service 的写入（管理员在 Halo 后台成员编辑里手填/粘贴链接、MCP 工具更新、直接改扩展资源）也能被 reconciler 兜底清掉。链接**内容**变了不影响渲染，所以只比「有没有」。
- **`EmailUtilsTest` 的断言过期**：0.0.30 把邮箱脱敏从 `20***@qq***.com` 改成保留域名 `20***@qq.com`（打码域名等于没说该去哪个信箱），测试没跟着改，`./gradlew build` 一直卡在这条。按现行规则改正。

### 说明

- 本地实测（0.0.31 与 0.0.32 各跑一次同一条路径，直接用控制台 API 改 `spec.qqFriendLink`，不经过认领接口）：
  - 0.0.31：清掉链接后 `PUT 200`，前台**立刻**仍是「已认证 4 / 未补全 0」，要等 5 分钟 TTL 才变 —— 与反馈一致。
  - 0.0.32：写回链接后前台在 **+1742ms** 变成「已认证 4 / 未补全 0 / 补全按钮 0」；清掉则同样在秒级变回未补全。慢的那 1.7s 是 reconciler 取到事件的时间，认领接口那条路是显式清，不存在这段延迟。
- 新增单测 `MemberFinderImplCacheTest#linkChangeEvictsCache`：状态、分组都不动、只把链接从无到有，断言 `evictIfVisibleStateChanged` 返回 `true`。原有 6 条缓存用例（未变化不清、新成员清、下架清、换分组清、PENDING 不清）全部照旧通过。
- 回退：`git revert` 本次提交后重新 `./gradlew build`。只想撤一半也行 —— 去掉指纹里的链接段就退回「只有认领会清缓存」，去掉 `doOnNext(evictCache)` 就退回「只靠 reconciler 兜底」。
- 版本 `0.0.31` → `0.0.32`（`build.gradle` / `src/main/resources/plugin.yaml` / `ui/package.json` 三处已对齐）。

---

## [0.0.31] - 2026-11-14

*影响面：只改前台「申请加入」弹窗里上传二维码的解码实现，接口、请求体、数据库字段、设置项一律未动；会员数据无需迁移。旧版对彩色码 / 圆点风格 / 深色反相截图 / 整屏截图解不出，升级后一并补齐。*

### 修复（小）

- **上传二维码提示「未识别到二维码内容」**：原实现只有一步 —— 按图片原分辨率取 `ImageData` 直接喂 `jsQR`，且没传 `inversionAttempts`。而这个入口要接的恰恰是 QQ 的码：颜色是蓝的（`#12b7f5`）而不是黑白，模块是圆点/圆角而非实心方块，深色模式下用户截图又是整张反相。这四种情况 `jsQR` 都稳定返回 `null`，代码没坏，是解码链太短。
- 新增 `decodeQr()` 五级降级链，命中即停：原图（带 `inversionAttempts: 'attemptBoth'`，正反相都试）→ 灰度（299/587/114 加权）+ min/max 线性拉伸 → Otsu 自适应二值 → 3 倍放大 + blur 1.2 + Otsu（边沿发虚）→ 8 倍放大 + blur 3 + Otsu（圆点风格）。每步都从原图像素深拷贝一份，避免上一步污染下一步；放大用 `imageSmoothingEnabled = false` 撑出方块，缩小用 `imageSmoothingQuality = 'high'`。
- 长边超过 1600 的实现图先等比缩到 1600，再按 `[1, 0.62, 0.4]` 三档重采样逐档重试 —— 手机整屏截图里二维码只占中间一小块，整图缩一档后码的相对尺寸变大，定位图案才能命中。
- 性能闸门：3 倍档只在短边 ≤ 800 时跑、8 倍档只在 ≤ 300 时跑，避免对 1080px 的图做 3000² 像素空转（圆点用例从 518ms 降到 477ms，其余用例 3–72ms）。
- 补上 `FileReader.onerror` 与 `img.onerror`：以前图片本身读不出来会静默走「未识别」，现在会明确提示读取失败。
- 失败文案从「未识别到二维码内容，请确认图片是否为 QQ 二维码。」改成「请换一张更清晰的截图，或手动填写好友链接。」—— 「确认是不是 QQ 码」是让用户自查一个他本来就答不上的问题，真正可操作的是换图或手填。

### 说明

- 实测 8 个用例全部正确解出 `https://qm.qq.com/q/vto1fVtYmQ`：标准黑码 300px 19ms、QQ 蓝 22ms、深色底反相 13ms、圆点圆角模块 477ms、1080×1920 整屏截图（码 260px）70ms、（码 160px）72ms、小图 120px 3ms、JPEG 压缩味 12ms。端到端也走真鼠标 + `DOM.setFileInputFiles` 塞 PNG 验过，提示变「已解析二维码并填入好友链接。」且链接回填成功。
- 主题侧 `src/js/modules/qq-link.js` 解的是同一种码，它已有 `inversionAttempts` 与一步二值化，但没有多尺度重采样与模糊放大这两层，对「整屏截图、码很小」仍可能失败；本轮未动主题，待需要时同步这套链。
- 回退：只需 `git revert` 本次提交（或 `git checkout <上个提交> -- widget/src/member-apply-widget.iife.js`）后重新 `./gradlew build`，解码即回到旧实现，弹窗间距/动效等其它改动不受影响。
- 版本 `0.0.30` → `0.0.31`（`build.gradle` / `src/main/resources/plugin.yaml` / `ui/package.json` 三处已对齐）。

---

## [0.0.30] - 2026-11-14

*影响面：成员下架从「按 QQ 号认人」改成「按成员资源名认人」；新增邮件审核流程（免登录审核页 + 一次性 token）与一个可选设置项 `supportEmail`。接口对旧调用方保留 `qq` 兜底，既有数据无需迁移。*

### 新增（中）

- **下架审核流程**：提交申请后给管理员（可选再抄送客服邮箱）发一封带审核链接的邮件，链接里是**一次性 token**——库里只存它的 SHA-256 摘要（`withdraw-token` 注解），明文只在邮件里，14 天有效；审核页 `GET /plugins/PluginMembers/withdraw/review` 免登录、只读，`POST` 同一路径执行通过/驳回，token 用完即清并写 `withdraw-reviewed-at`。驳回理由存 `withdraw-reject-reason`，同步进结果邮件。
- **`supportEmail` 设置项**（「通知」分组）：下架/撤回的处理邮件分别发给管理员邮箱与客服邮箱，是**两张独立订阅各收一封**，不是 cc；留空则只发管理员。
- **受理回执订阅** `user-member-withdraw-receipt`：申请人自己的 QQ 邮箱收到「已收到申请」，与管理员那封分开。
- **审核页的角色权限**：`api.plugin.halo.run` 的 `plugins/withdraw` + `create`。少了这条，邮件里的按钮点下去会被踢到 `/login?authentication_required`，免登录链接等于白做。

### 改动（中）

- **下架申请按成员定位**：请求体新增 `member`（成员资源名），优先按名取成员、取不到再回落 `qq`；验证码与限流 key 相应分成 `withdraw:member:xxx` / `withdraw:qq:xxx` 两套命名空间，避免同一 QQ 号在不同成员之间串用配额。收件地址统一走 `EmailUtils.resolveEmail(登记邮箱, QQ)`，成员没登记邮箱时兜底 `<qq>@qq.com`，两者都没有回 409 `withdraw-no-mailbox`。
- **邮箱脱敏保留域名**：`20***@qq***.com` 等于什么都没说，改成 `20***@qq.com`（本地部分照旧打码）。
- **措辞统一**：设置项与文案里的「撤回」改为「下架」（`autoApproveWithdraw` 的 label/help、管理员站内通知说明），与前台「申请下架」对齐。
- **申请弹窗**：开合动效改为 keyframes（遮罩淡 `background-color`、面板 280ms 上浮），字段行距与内距整体放开（行距 0.8→1.15rem、表单四周 1.3/1.35rem、输入框 8px 内距、底部按钮 0.9rem 上边距），标签对齐从写死 `line-height` 改成跟随输入框。

### 说明

- 与 `theme-nucma` 0.1.23 同批：主题侧新增卡片右下角「申请下架」入口，`data-withdraw-member` 就是这里的 `member`；插件没升时入口仍在但提交会失败，需同批上线。
- 版本 `0.0.27` → `0.0.30`：本轮为逐次改间距/动效连续打了几个包，最终交付 `0.0.30`，中间号不入库。

---

## [0.0.18] - 2026-11-13

*影响面：成员数据多一个可选字段、成员编辑/创建弹窗多一个下拉。老数据无此字段，按「品牌红」渲染，接口与既有数据向后兼容。*

### 新增（小）

- **成员工作证版式 `badgeStyle`**：`MemberSpec` 新增 `badgeStyle`（`red` / `gold`，历史数据为空按 `red`）；成员创建弹窗默认 `red`，编辑弹窗可切换，`ui/` 侧类型同步补齐。
- 黑金工牌从此由**成员自己的字段**决定，不再依赖主题设置里的「黑金工牌成员」名单；主题侧 `theme-nucma` 0.1.10 读 `spec.badgeStyle` 出卡（`data-badge-style`），插件没升时字段为空、全体红卡，不报错。

### 说明

- 与 `theme-nucma` 0.1.10 同批合入；原名单式的黑金成员需在成员编辑里重新选一次「黑金」，否则回落红卡。
- 版本由 `0.0.17` 升到 `0.0.18`：cqxql 侧沿用了已发布的 `0.0.17`，按规则 7 合并时升号。

---

## [0.0.17] - 2026-11-11

*影响面：控制台定时任务页的错误呈现与重试策略、自助申请免填邮箱、MCP 申请审核工具、认领接口防枚举、撤回查询走索引。接口与既有数据向后兼容。*

### 修复（中）

- **定时任务配置页读不到配置**：页面原来只显示一句「可能是无权限或服务异常」，看不出卡在哪。现在按状态码给可操作提示——403 指出账号缺插件授予的成员管理权限、404 指出插件可能正在升级/重启、401 提示重新登录、其余带 HTTP 状态与后端 detail。重试策略改为定向：401/403 不重试，其余（升级窗口内的 404、网关 5xx）重试两次、指数退避上限 4s。分页回到 1 基（Halo 列表接口 `page<1` 会被服务端钳到 1；此前改成 0 并在注释里写「扩展列表分页是 0 基」是错的，属等价空操作）。
- **自助申请不再填邮箱**：申请表单删掉邮箱输入行，提交时以 QQ 号推导 `<qq>@qq.com`（前端推导 + 服务端兜底），避免申请人填错或填别处邮箱导致通知发不到；控制台与 MCP 展示对老数据回落推导值。
- **认领未命中不再 404**：`/members/-/claims` 校验未命中改为与「校验失败」同形返回（400/409），消除 QQ 号存在性枚举。
- **撤回发码/提交查询走索引**：按 `spec.qq` + `spec.email` 索引查询，索引异常回退全表扫描。

### 新增（中）

- **MCP 申请审核工具**：新增 `list_member_submissions`（待审申请列表）/ `approve_member_submission` / `reject_member_submission` / `get_member_cron_config`（定时任务配置），运行态暴露为 `PluginMembers__*`；沿用 manage 角色模板，MCP 插件缺席时不影响启动。

### 说明

- 与 theme-nucma 0.1.1 同批发版；主题用 `pluginFinder.available('PluginMembers','>=0.0.16')` 判断，本版无需主题同步改动。

---

## [0.0.16] - 2026-11-09

*影响面：成员数据模型新增「备注」字段（仅工作证背面展示）；后台新增「前台展示」设置组（成员卡学校显示方式四选一 + 卡片列数）；主题模板新增两个 Finder 方法读取该配置；另含两处审查整改（认领改名上限、撤回中间态）。接口与既有数据向后兼容。*

### 新增（中）

- **成员 `spec.remark`（备注）**：仅用于 404 页工作证背面的「成员档案」简介，前台成员卡不显示。控制台「创建成员」「编辑成员」表单新增「备注」多行输入项（可空），编辑走 JSON Patch 持久化。未填时主题回落到已废弃的 `spec.description`。
- **「前台展示」设置组（`display`）**：从主题迁入，含两项——
  - `schoolDisplayMode` 成员卡显示学校：`school`（学校全名）/ `alias`（学校简名）/ `name_school`（名称 + 学校全称）/ `name_alias`（名称 + 学校简称），默认 `name_school`；非法值回落 `name_school`。
  - `cardColumns` 卡片每行列数：1–6，默认 4，越界收敛到区间内。
- **Finder 方法**：`MemberPublicQueryService` 新增 `schoolDisplayMode()` / `cardColumns()`，供主题模板 `${memberFinder.schoolDisplayMode()}` / `${memberFinder.cardColumns()}` 调用。两者都走 `SettingConfigMember#getBasicConfig()`，`display` 组在 `merge(...)` 里并入 `BasicConfig`，缺省时用 `effectiveXxx()` 回退默认值。

### 修复（小）

- **设置组装配补第 6 个 group**：`SettingConfigMemberImpl` 的 `Mono.zip` 由 5 组扩到 6 组并同步 `merge(...)` 签名，避免新增 `display` 组后其余组读取错位。
- **认领改名长度校验真正生效**（审查整改）：`SecurityService.isValidDisplayName` 新增带 `maxLength` 的重载，认领改名改调 100 上限——原实现写死 50，界面承诺「2-100 个字符」却按 50 拒绝；错误文案同步修正为「账号名称不合法（2-100 个字符…）」。
- **成员撤回消除两段更新中间态**（审查整改）：自动通过路径改为「配置先读」——单次 update 直接置 REJECTED（原路径先 WITHDRAW_REQUESTED 再自动驳回，两次更新间可能卡中间态）；手动审核路径同样单次 update 置 WITHDRAW_REQUESTED。

### 依赖（小）

- **theme-nucma 需 0.0.26+（本批主题改动后）**：主题用 `pluginFinder.available('PluginMembers','>=0.0.16')` 判断，旧版本插件下自动回落 `name_school` / 不设列数，不会报错。主题侧同时删除了自己的 `appearance.card_columns`，本版本起列数只有这一个来源。


---

## [0.0.15] - 2026-11-09

*影响面：成员数据模型新增「学校简名」字段，控制台创建/编辑成员表单可填写；前台主题成员卡将优先展示简名。*

### 新增（中）

- **成员 `spec.schoolAlias`（学校简名）**：成员卡优先展示的简称（例如「清华」），留空时前台回落显示「所属学校」全名。控制台「创建成员」「编辑成员」表单新增「学校简名」输入项（可空），编辑走 JSON Patch 持久化。该字段为可选展示字段，不参与提交校验、认领流程与统计口径；前台成员卡展示需 theme-nucma 0.0.25+。



*影响面：控制台后台的加载失败反馈、翻页体验、复制链接兼容性，以及认领令牌查询与两处死代码清理。均为审查报告（2026-11-08）整改，接口与数据格式不变。*

### 修复（小）

- **认领令牌验证改走索引**：`ClaimTokenService.validateToken` 原来每次认领都全表 list 成员再内存比对，成员越多越慢；现为 `annotations.claimToken` 注册 `IndexSpecs` 并改索引查询。索引查询异常时回退全表扫描（认领链接不因索引问题失效），但「查不到」不触发回退，避免无效令牌成为全表扫描入口。
- **控制台加载失败不再伪装成空列表**：成员列表、认领链接管理、自助提交列表、撤回记录、定时任务五处补 `isError` 分支，403/500 显示「可能是无权限或服务异常 + 重试」；此前一律渲染成「暂无数据」。
- **复制认领链接兼容非安全上下文**：`navigator.clipboard` 在 http 站点为 undefined 会直接抛错，现降级 `document.execCommand('copy')`，仍失败提示手动复制。
- **原生 confirm 换成 Halo 对话框**：邮件分发与单条作废两处改 `Dialog.warning`，作废样式为 danger 且请求期间保持加载态。
- **翻页/改筛选不再闪空表**：自助提交列表加 `keepPreviousData`（vue-query v4 参数名）。
- **组内切换箭头可键盘操作**：成员卡的「上一个/下一个」由 `<span @click>` 换成 `<button type="button">`，补 `aria-label`。
- **认领管理两张表加横向滚动容器**：窄屏不再顶破卡片。

### 清理（小）

- 删掉零调用的 `MemberFinder#listMembersByGroup`（接口 + 实现，含传 null 会 NPE 的隐患）与空的 `MemberReconciler#cleanDeprecatedPurposeField`（只打一条 debug 日志、注释却承诺清理数据）。
- 删掉控制台 API 客户端里从未调用的 `exportCsv` / `exportJson` 死接口。
- 成员列表轮询：有成员/分组正在删除时的全量重拉由 1s 降到 3s，后台标签页默认不轮询。

### 依赖（小）

- **vue-router 升到 ^5.4.0**：构建时 `vue-router` 被外置给 Halo 宿主（Halo 2.27 的 Console 提供 5.1.0），本地依赖只决定类型检查口径；升到同大版本后不再出现「provider 4.6.4 / host 5.1.0 跨大版本」的构建警告。代码里仅一处 `router.push(...)`，`pnpm typecheck` 通过。

---

## [0.0.13] - 2026-11-08

*影响面：学校关联分析（AI）调用超时。来自关系网专项核实 N15。*

### 修复（小）

- **AI 关系分析加 30s 超时**：`AiSchoolAffinityService` 模型调用链加 `timeout(30s)`，超时按「分析失败」降级为空结果（前端显示 AI 不可用，失败不缓存可重试），不再出现 AI 卡死拖住端点与前端等待的情况。

---

## [0.0.12] - 2026-11-08

*影响面：成员撤回接口的线程占用与邮件/QQ 校验口径。均为审查报告（2026-11-08）D7/D8 整改，接口行为与响应内容不变。*

### 变更（小）

- **撤回通知改响应式链**：`MemberWithdrawEndpoint` 的验证码 / 待审 / 自动通过三类通知从「逐步 `block()`（最坏串行 3-4 段、单请求可占 boundedElastic 线程约 40-50 秒）」改为 `subscribe → then(emit)` 响应式链 + 整链单 `timeout(10s)`；配置读取在撤回主流程只读一次并传参复用，删掉通知方法内部的重复读取。通知失败语义不变：验证码场景作废验证码并回 502，撤回主流程只记日志不吞结果。
- **邮箱/QQ 校验收口**：格式正则三处复制（MCP / 自助提交校验器 / `SafeEmail` 注解）收口 `SecurityService.isValidEmail` / `isValidQq`（常量 `EMAIL_PATTERN` / `QQ_PATTERN`），防漂移；MCP 的临时邮箱拦截逻辑保持不变。

---

## [0.0.11] - 2026-11-08

*影响面：成员通知发布稳定性、认领发码链路超时、MCP 工具字段校验补漏。均为审查报告（2026-11-08）整改。*

### 修复（小）

- **通知发布无超时**：`NotificationReasonPublisher` 5 处 `block()` 全部加 10 秒上限（`NOTIFY_TIMEOUT`），通知中心不可用时不再无限挂起调用方。
- **认领发码超时**：`MemberClaimEndpoint.publishClaimCode` 的订阅 + 发码链路补 `timeout`，行为与提现通知同口径。
- **MCP 校验补漏**：`update_member` 补 `groupName` / `background` 校验（新方法 `isValidGroupName` / `isValidBackground` 下沉 `SecurityService`），`displayName` 补 2–50 长度上限，与自助提交（`MemberSubmitRequestValidator`）同口径；`batch_update_members` 接线同一批校验。

---

## [0.0.10] - 2026-11-08

*影响面：成员提现通知的稳定性、MCP 工具 update_member / batch_update_members 的字段校验。*

### 修复（小）

- **提现通知超时与异常隔离**：`MemberWithdrawEndpoint` 所有通知调用的 `.block()` 加 10 秒超时（`NOTIFY_TIMEOUT`），并 try-catch 包裹通知调用，通知失败（超时 / 网络异常）不影响主提现流程。

### 变更（小）

- **MCP 字段校验**：`MemberMcpQueryProvider` 的 `update_member` 复用 `SecurityService` 校验 displayName / email / school / qq，`batch_update_members` 校验 school，非法值（控制符、表情、超长、畸形邮箱）拒写入公示卡片，与自助提交 / 认领口径统一。

### 说明

- `./gradlew test` 全绿（测试构造更新为 7 参以匹配注入 SecurityService）。

---

## [0.0.9] - 2026-11-06

*影响面：临时邮箱检测、成员自助认领的昵称/学校校验、学校关联分析接口的缓存与限流。*

### 安全

- **临时邮箱域名清单扩充**：`SecurityService.isTemporaryEmail` 原先只硬编码 6 个域名（`10minutemail.com` / `mailinator.com`…），临时邮箱服务别名成百上千，轻易绕过。现扩充到 50+ 知名域名（含 `guerrillamail` 的 `sharklasers.com` 等别名），并修正两处边界：无 `@` 或 `@` 后为空的畸形输入不再把整串当域名去比；域名去掉末尾 FQDN 点再比对。清单改用 `HashSet(List.of(...))`，避免 `Set.of` 遇重复元素抛异常导致整个类静态初始化失败。黑名单仍非唯一防线，配合验证码 + 限流构成纵深防御。
- **学校关联分析接口防缓存击穿烧钱**：`SchoolAffinityEndpoint` 匿名可访问，每次 30 分钟缓存过期后的第一个请求会触发真实大模型调用，而缓存是单个 `volatile` 字段、无锁无单飞——过期瞬间 N 个并发请求会同时发起 N 次 LLM 调用。现改为「单飞」：同一签名的并发请求共享一个在途 Mono，只有第一个订阅者真正调用大模型，其余复用；失败不写缓存；另对匿名接口加 IP 限流（10 次/10 分钟），防被当免费 LLM 刷。

### 变更

- **认领昵称/学校校验与自助提交口径统一**：认领路径 `applyProfile` 原先只查「非空 + 长度」，会放行控制符、表情等非法字符进入公示卡片，与成员自助提交（查字符集 + 长度）两套口径。现昵称、学校都复用 `SecurityService` 的字符集校验（昵称放宽到 100 字上限，学校查长度 + 字符集）。

### 说明

- 新增 `SecurityService.isValidDisplayName`，与 `MemberSubmitRequestValidator` 的 `DISPLAY_NAME_PATTERN` 一致。
- `./gradlew test` 202 个测试全部通过。

---

## [0.0.8] - 2026-11-06

*影响面：认领链接管理接口与权限、全部错误响应体、MCP 工具实现（工具清单不变）。*

### 安全

- **认领令牌可被未登录访客整表拉走**：「列出认领令牌」「信息不完整的成员」两条 GET 端点原先与匿名认领流程一起放在 `api.plugin.halo.run` 分组。Halo 核心的 `role-template-public-apis` 对该分组授的是通配 `resources: ["*"]` + `verbs: ["get", "list"]`——也就是**插件自己写什么规则都拦不住这个分组下的任何 GET**。结果是任何访客访问 `GET /apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/claims` 都能拿到全部成员的认领令牌和现成的认领链接（令牌等于成员身份凭证），而同一组路由的生成/作废反倒会被 RBAC 拦住，形成"看得见、改不了"的假象，很容易测不出问题。现在把这 5 条管理路由整体搬到 `api.member.plugin.halo.run`：该分组没有核心通配规则，匿名访问直接被拦成登录跳转，登录用户还要过角色模板里 `members/claim*` 的规则。认证后的管理端调用路径同步改为 `/apis/api.member.plugin.halo.run/v1alpha1/members/-/claims`（列表）、`.../members/-/incomplete`、`.../members/-/claims-generate`、`.../members/-/claims-distribute`、`DELETE .../members/{name}/claim`。

### 变更

- **错误响应统一为一种形态**：此前同一个插件里有 5 套写法（problem+json、跨类复用的内嵌 record、两份各自的 `ErrorResponse{message}`、`{success:false,message}`、以及 `{code,message,details,timestamp}`），前端只能按端点猜字段。现在统一为 RFC 7807：`type` / `title` / `status` / `detail` 四个标准字段，`code` / `errors` / `traceId` / `timestamp` 作为扩展字段**平铺在顶层**（不嵌套子对象）。**升级提示**：如果主题或第三方脚本读过旧的 `message` 字段，要改读 `detail`（本仓主题侧已同步，见主题 0.0.13）。
- **MCP 工具实现按域拆成 5 个 provider**：原来 2,664 行的单文件拆为成员查询 / 分组 / 审核 / 认领 / 统计五个类，加共用基类与 `MemberMcpAudit`（统计与巡检共用同一套判定，避免两边口径漂移）。`mcp-tool-provider` 扩展点是多实例扩展，拆分后**工具名、参数与返回结构完全不变**。

### 说明

- 认领令牌仍以明文存进成员注解。这是有意保留的：管理端要能把链接整条复制出来重新分发，存散列就变成"只在生成时显示一次"，与现有运营流程冲突。可控之处在别处——令牌 256 位随机、默认 7 天过期、可按成员作废，读取它的接口已全部收进需要登录的 `api.member` 分组，公开端点只回裁剪过的 metadata、不回注解。理由与边界写进了 `ClaimTokenService` 的注释。
- `CONTRIBUTING.md` 里指向工作区外脚本的路径改成了 Halo 官方《插件开发 · 本地调试》，单独 clone 仓库也能照做。

---

## [0.0.6] - 2026-11-03

### 修复

- **数据巡检把「分组存在」误报成「分组缺失」**：成员的分组字段存的是分组资源名（如 `member-group-xxxx`），巡检却拿它去比对分组的显示名（如「重庆地区」），两者永远对不上，于是所有有分组的成员都被算成失配。巡检改为同时认资源名与显示名，既有数据不再被误报。
- **补一条覆盖线上真实数据形态的单测**：此前巡检的测试用显示名做归属，与线上按资源名存储的形态不符，问题因此没被测出来。

---

## [0.0.5] - 2026-11-03

### 修复

- **定时任务的执行周期填错了也照样保存**：cron 输入框只有「必填」校验，后端也不验格式，写错的值会存成一个永远不跑的任务，站长以为清理已经开着。保存前按 Spring 的 6 段格式与 7 个 `@` 预设校验，不符合时直接提示期望格式。
- **只读账号能拨动定时任务表单**：保存按钮已经按 `manage` 权限隐藏，但开关与输入框本身仍可随意改动，改完才发现存不了。无 `manage` 权限时整个表单禁用。
- **认领链接的过期时间格式与全站不一致**：用的是浏览器 `toLocaleString`，同一页面里出现两种时间写法。统一走 `formatDatetime`。
- **删掉末页最后一条记录后停在空白页**：总页数变少但页码不动，列表空着、分页器还停在已不存在的页。总数变化时自动回退到最后一页。
- **控制台页头标题与路由标题不一致**：路由写「申请记录」、页头写「成员自助提交管理」。统一为「申请记录」。

### 变更

- 设置组「学校关联分析（关系网连线）」改名「关系网分析」，help 写明与主题「成员页与关系网」组的分工：插件是总闸（允不允许算、算什么），主题是分闸（画不画、阈值、是否显示依据），两处都开才会有连线。
- 删除零调用的控制台接口（`member.get` / `member.update` / `memberGroup.get` / `memberGroup.update`）与三个死文件（两个旧版弹窗、一个无引用的取数组合式函数），以免后来者照着它们写出不刷新的代码。

---

## [0.0.4] - 2026-11-03

### 修复

- **批量导入永远显示「成功 0 个」**：控制台读的是 `data.succeeded`，后端返回的字段叫 `success`，两者不一致导致成功数恒为 0（失败数是对的）。改为按 `BatchOperationResult` 类型读取，并把导入调用收进 `api` 客户端，字段名写错会直接编译报错；顺带在结果提示里列出前三个失败项，导入成功后刷新列表。
- **批量导入的默认分组只能手打，填错不报错只静默归入「未分组」**：`spec.groupName` 必须等于分组资源名（`metadata.name`），而输入框是自由文本，写显示名或不存在的名字都不会被拒绝，导入完成后前台分组是空的。默认分组改为只列出真实分组的下拉（显示「显示名（资源名）」），后端入库前再按资源名 / 显示名各试一次，命中显示名自动换成资源名；两种都不是时保留原值并记一条日志（旧数据里可能真有手写分组名，静默改掉更糟）。
- **导入模板照着填就是全员未分组**：模板示例的 `groupName` 列写的是「校友」这种显示名。现在下载模板时按当前选中的默认分组（或第一个分组）填真实资源名，页面上也注明该列要写分组标识。
- **空的 CSV 单元格不再写成空字符串**：分组列留空时旧实现写入 `""`，而「未填分组」的判定用的是 `groupName == null`，空串会绕过默认分组变成一个无名分组。
- **新建 / 编辑 / 删除 / 移动成员后主列表不刷新**：成员管理页的取数键是 `plugin:members:grouped-members`，而所有变更入口失效的是 `plugin:members:members`，键不匹配使失效调用全部变成 no-op，必须手动刷新才能看到结果。查询键统一收进 `api/query-keys.ts`，变更后统一失效成员相关的全部视图（列表、分组视图、分组、申请记录、撤回记录）；分组增删改另走 `invalidateMemberGroupViews`。
- **只有查看权限的账号进「撤回记录」就是一堵 403 报错墙**：该 tab 读的是仅 manage 可访问的 `console .../members/withdraw-requests`，但所在页面路由只要求 view，tab 与批准/拒绝按钮都没有权限门。现在按当前账号角色的 `ui-permissions` 过滤 tab（无 manage 时不出现「撤回记录」，直接带 `?tab=withdrawals` 进入会回落到「提交记录」），撤回接口在无权限时不再发请求，按钮补 `v-permission`；成员页「认领链接」入口同样按 manage 显示。
- **成员申请了撤回，控制台里既看不出来也筛不出来**：申请记录页的状态文案只映射了三种，`WITHDRAW_REQUESTED` 显示成「未知」，筛选下拉里也没有这一项，状态流转在控制台断链（成员卡片上的徽标是对的）。补上「撤回中」文案、warning 色与筛选项。
- **批量通过 / 批量删除 / 删除成员失败时没有任何反馈**：三处确认框的 `onConfirm` 直接 `await`，请求失败时对话框静默关闭，站长以为操作成功了。补 `try/catch` 并用后端返回的原因提示，失败时不清空已选项。
- **新建 / 编辑成员被后端拒绝时界面毫无反应**：两个弹窗的 mutation 只有 `onSuccess`，QQ 重复、字段不合法、权限不足都只表现为按钮从加载态恢复。补 `onError` 并展示后端原因；编辑弹窗里的「删除」同样补了失败提示。
- **认领链接页的勾选框是纯装饰**：列表能勾选、有全选，但没有任何批量动作消费它。补「作废选中」按钮，逐条下发删除并用 `allSettled` 汇总，一条失败不影响其余链接。

---

## [0.0.3] - 2026-11-03

### 新增

- 头像代理接口 `GET /apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/avatar?url=`（匿名可读）：成员页「保存工作证」要把头像画进画布再导出 PNG，而 QQ 头像 CDN 不返回 CORS 头，`<img>` 能显示、`fetch` 与画布绘制都会被拒绝，导出图上的头像位置只剩占位字母。该接口把头像以同源地址取回，前端即可直接绘制。
  - 地址走白名单：仅 `q1/q2/q3/q.qlogo.cn` 与 `thirdqq.qlogo.cn` 的 `/g`、`/headimg_dl` 两个路径，强制 https、不带端口与 userinfo，不跟随跳转，避免匿名接口被当成 SSRF 跳板。
  - 体积上限 3 MB、连接 3s / 请求 5s 超时，边读边限长；结果按地址缓存 30 分钟（上限 256 条），响应带 `Cache-Control: public, max-age=86400`。
  - 匿名角色新增 `plugins/avatar` 的读权限。

### 升级提示

- 主题需 0.0.4+ 才会把工作证头像改走该接口；旧版本主题、旧版本插件仍按原逻辑退回字形占位。

---

## [0.0.2] - 2026-11-02

### Security

- 发码防枚举：限流键去掉 QQ 号（改「IP + 全站」两层），命中与否统一 200 + 同一文案，不再回显邮箱掩码、不再用 404 区分号码是否存在。
- 验证码加尝试次数上限：同一验证码连续 5 次校验失败即作废，防 6 位码穷举。
- 删除从未接入的 `@SafeContent` 校验链（注解 0 处使用的死代码，接入反而会误杀含 `select` 等词的正常校名）。
- token 认领路径补 IP 限流与「QQ 链接已设置 → 409」，与 QQ 认领路径对齐。
- 公开端点获取创建许可从无限自旋改为 `tryAcquire(3s)`，超时返回 429。
- 后台批量删除 / 移动分组改走单接口并补错误 Toast（原来异常被对话框吞掉）。
- 内部异常细节不再外泄：错误文案统一分类翻译，堆栈只进日志。

### Fixed

- 批量导入导出七项：失败清单不再包含成功行；单行脏数据不再整批归零；列数不足不再静默丢行；重复导入按 QQ / 邮箱去重并报「跳过重复」；引号表头不再整批失败；导出补 UTF-8 BOM（Windows 中文 Excel 不再乱码）；导入资源名按 `[a-z0-9-]` 白名单清洗。
- 并发「批准」+「拒绝」撤回审核各写各的、成员收到两封矛盾邮件：按成员名串行化 + 乐观锁兜底，后到者得 409。
- 管理端改 CRD 状态后前台不刷新：Reconciler 指纹兜底，状态或分组真正变化才失效对应缓存（实测 35 → 36 → 35）。
- 发码链路移除全部 `.block()`：改为同步准备 + 响应式发送，避免高并发时占满共享 `boundedElastic` 池。

### Performance

- 成员判重从每次全表扫描改为索引查询（新增 `spec.qq` / `spec.email` / `spec.groupName` / `spec.school` 四个索引），索引重建期查询失败自动回退全表。
- 成员排序预解析时间戳（`MemberVo.joinedAtTs`）：1000 人乱序排序从 255ms 降到 14ms 以内，比较器不再刷 warn。
- 已通过成员分页只缓存一份全量有序列表，翻页在内存切片，不再每页存一份缓存。
- 缓存写入改惰性清理（每 32 次写清理一次过期项），`getStats` 不再有清理副作用。
- 后台列表查询下推到索引，`MemberVo` 转换挪到过滤之后。
- Reconciler 读配置 / 订阅通知统一补 5s 超时与降级，不再可能占死 controller worker。

### Compatibility

| 依赖 | 版本 |
| --- | --- |
| Halo | `>= 2.27.0`（升级后首次启动会重建 Member 索引） |
| 主题 `theme-nucma` | `0.0.2`（可选，缺失时插件默认页仍可独立渲染） |

---

## [0.0.1] - 2026-11-02

### Features

- **成员与分组**：在控制台创建、编辑、筛选和批量管理成员；分组用于组织公开名册，主题可按分组展示已通过成员；资料字段覆盖头像、学校、QQ、邮箱、好友链接与成员背景；申请状态含待审核、已通过、已拒绝、下架与撤回。
- **访客自助申请**：内置 `MemberApplyWidget`，主题调用 `MemberApplyWidget.open()` 即可打开；`/members` 自动显示浮动入口；申请者可选分组、填昵称与学校，邮箱由 QQ 号拼接，也可上传二维码解析好友链接；可选一次性 `challengeId` 图形验证码；支持默认分组、禁止申请分组、自动通过与自动处理撤回。
- **审核与通知**：通过、拒绝、重新通过、下架、撤回处理，拒绝与下架可填原因；提交记录按状态、分组、关键词与时间筛选；可选邮件通知覆盖新申请、审核结果、撤回验证码与结果，且仅在状态变化时发送，普通资料编辑不重复发审核邮件。
- **成员认领**：管理员生成带 token 与有效期的一次性认领链接，成员自助补全 QQ 加好友链接；验证方式可选图形验证码或发往成员 QQ 邮箱的邮箱验证码；链接可列出与吊销；前台「补全 QQ 链接」与认领共用同一套校验（仅接受 `qm.qq.com` 域）。
- **关系分析**：按学校聚合成员并给出强弱结论，供主题关系网连线使用；依赖 AI Foundation，未安装或后台关闭时返回稳定错误码，不影响成员页其他功能。
- **MCP 工具（27 个）**：分组治理、申请与撤回查询、认领令牌管理、数据质量审计、批量更新（默认 `dryRun=true`）、关系分析、成员概览快照等；查询需查看权限，写入需管理权限，**成员本身不提供删除 / 合并**。
- **主题集成**：公开 `memberFinder`；`/members` 路由注入 `groups`（已按 `?group=` 过滤）、`allGroups`（全量，筛选条必须用它）、`currentGroup`、`pluginName`；页面写入 `plugin:PluginMembers:members` 模板标识。

### Security

- 匿名申请接口做输入校验并按 IP 限流；可选 IP / User-Agent 黑名单与空 UA 拦截。
- 匿名端点只开必要能力，管理能力走 RBAC；错误响应遵循 RFC 7807。
- 可选定时清理已拒绝或长期待审核记录，并保留上次执行结果。

### Compatibility

| 依赖 | 版本 |
| --- | --- |
| Halo | `>= 2.27.0` |
| 主题 `theme-nucma` | `0.0.1`（可选，缺失时插件默认页仍可独立渲染） |

### 安装

后台「插件 → 安装」上传 `plugin-members-0.0.1.jar`；重复上传即为覆盖，成员数据、分组与设置均保留。
