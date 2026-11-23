/**
 * Member Apply Widget - 成员申请弹窗组件
 * 使用方式: MemberApplyWidget.open()
 *
 * 依赖插件: PluginMembers
 * API 端点: /apis/api.member.plugin.halo.run/v1alpha1
 */

(function(window) {
  'use strict';

  const API_BASE = '/apis/api.member.plugin.halo.run/v1alpha1';
  const VERIFY_CONFIG_ENDPOINT = '/apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/verification-config';
  const widgetScriptUrl = document.currentScript && document.currentScript.src;
  const WIDGET_ASSET_BASE = widgetScriptUrl
    ? new URL('.', widgetScriptUrl).href
    : '/plugins/PluginMembers/assets/static/';

  function parseJsonResponse(response) {
    return response.text().then(function(text) {
      var contentType = response.headers.get('content-type') || '';
      var redirectedToLogin = response.redirected
        && /\/login(?:[?#]|$)/.test(response.url || '');
      var data = null;
      try {
        data = text ? JSON.parse(text) : null;
      } catch (_) {
        if (response.status === 302 || redirectedToLogin) {
          throw new Error('成员公开接口未授权，请管理员在 Halo 控制台重新安装或升级成员插件');
        }
        throw new Error(!contentType.toLowerCase().includes('json')
          ? '成员接口返回格式错误'
          : '成员接口响应解析失败');
      }
      if (!response.ok) {
        var failure = new Error(data && (data.message || data.detail) || ('HTTP ' + response.status));
        failure.status = response.status;
        failure.problemType = (data && data.type) || '';
        throw failure;
      }
      return data;
    });
  }

  let modal = null;
  // 退场动画期间用来还原状态；不清掉的话「关→立刻再开」会被上一轮的定时器把新弹窗收掉
  let closeTimer = null;
  let form = null;
  let tip = null;
  let submitBtn = null;
  let groupSelect = null;
  let groupTrigger = null;
  let groupLabel = null;
  let groupMenu = null;
  let groupsLoaded = false;
  let captchaSheet = null;
  let captchaImage = null;
  let captchaInput = null;
  let captchaHint = null;
  let captchaError = null;
  let captchaOkBtn = null;
  let captchaCloseTimer = null;
  let emailCodeRow = null;
  let captchaChallengeId = '';
  let captchaRequired = false;
  let captchaLoading = false;
  let emailCodeRequired = true;
  let verificationLoaded = false;
  let verificationPromise = null;   // 配置在途的 promise：点发码时先等它落到，避免图码开关还没读到就绕过闸门
  // 邮箱验证码（发往填的 QQ 邮箱）：图码是发码闸门，邮箱码才是申请凭据
  let emailCodeInput = null;
  let sendCodeBtn = null;
  let sendCodeText = null;
  let codeHint = null;
  let codeSending = false;
  let countdownTimer = null;
  let emailCodeSent = false;

  function createModal() {
    const html = `
      <div id="memberApplyModal" class="member-apply-widget-modal" onclick="if(event.target===this)MemberApplyWidget.close()">
        <div class="member-apply-widget-modal-box" role="dialog" aria-modal="true" aria-labelledby="memberApplyTitle">
          <div class="member-apply-widget-modal-header">
            <h3 id="memberApplyTitle" class="member-apply-widget-modal-title">申请加入成员</h3>
            <button type="button" class="member-apply-widget-modal-close" onclick="MemberApplyWidget.close()" aria-label="关闭">
              <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M18 6 6 18M6 6l12 12"></path>
              </svg>
            </button>
          </div>
          <form id="memberApplyForm" class="member-apply-widget-modal-form" onsubmit="return false">
            <div class="member-apply-widget-form-row">
              <div class="member-apply-widget-qq-field">
                <div class="member-apply-widget-qq-row">
                  <div class="maw-field">
                    <input class="member-apply-widget-form-input" id="ma-qqFriendLink" name="qqFriendLink" type="text" placeholder="https://qm.qq.com/..." />
                    <label class="maw-float-label" for="ma-qqFriendLink">链接</label>
                  </div>
                  <button type="button" class="member-apply-widget-btn-mini" onclick="document.getElementById('ma-qrFile').click()">上传二维码</button>
                </div>
                <div class="member-apply-widget-form-hint member-apply-widget-qq-hint" id="ma-qrHint" hidden></div>
                <input type="file" id="ma-qrFile" accept="image/*" style="display:none" onchange="MemberApplyWidget.parseQrCode(this)" />
              </div>
            </div>
            <div class="member-apply-widget-form-row">
              <div class="maw-field">
                <input class="member-apply-widget-form-input" id="ma-school" name="school" type="text" required placeholder="请填写学校全称，不要填简称" />
                <label class="maw-float-label" for="ma-school">学校全称 <span class="member-apply-widget-form-req">*</span></label>
              </div>
            </div>
            <div class="member-apply-widget-form-row">
              <div class="maw-field">
                <input class="member-apply-widget-form-input" id="ma-displayName" name="displayName" type="text" required maxlength="50" placeholder="2-50 字符" />
                <label class="maw-float-label" for="ma-displayName">账号名称 <span class="member-apply-widget-form-req">*</span></label>
              </div>
            </div>
            <div class="member-apply-widget-form-row">
              <div class="maw-field">
                <input class="member-apply-widget-form-input" id="ma-qq" name="qq" type="text" inputmode="numeric" maxlength="12" placeholder="5-12 位数字" />
                <label class="maw-float-label" for="ma-qq">QQ号 <span class="member-apply-widget-form-req">*</span></label>
              </div>
              <div class="member-apply-widget-form-hint">审核结果发往 QQ 邮箱（QQ号@qq.com），仅管理员可见。</div>
            </div>
            <div class="member-apply-widget-form-row">
              <div class="member-apply-widget-select" id="ma-groupName-wrap">
                <button type="button" class="member-apply-widget-select-trigger" id="ma-groupName-trigger" aria-haspopup="listbox" aria-expanded="false">
                  <span class="member-apply-widget-select-value" id="ma-groupName-label">选择分组</span>
                  <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="m6 9 6 6 6-6"/></svg>
                </button>
                <div class="member-apply-widget-select-menu" id="ma-groupName-menu" role="listbox" hidden></div>
              </div>
              <select class="member-apply-widget-form-input" id="ma-groupName" name="groupName" required hidden>
                <option value="">加载中...</option>
              </select>
              <div class="member-apply-widget-form-hint" id="ma-groupHint"></div>
            </div>
            <div class="member-apply-widget-form-row" id="ma-emailCodeRow">
              <div class="member-apply-widget-captcha-row">
                <div class="maw-field">
                  <input class="member-apply-widget-form-input" id="ma-emailCode" name="code" type="text" inputmode="numeric" maxlength="6" autocomplete="off" spellcheck="false" placeholder="6 位数字" />
                  <label class="maw-float-label" for="ma-emailCode">验证码 <span class="member-apply-widget-form-req">*</span></label>
                </div>
                <button type="button" class="member-apply-widget-btn-mini" id="ma-sendCodeBtn"><span id="ma-sendCodeText">发送验证码</span></button>
              </div>
              <div class="member-apply-widget-form-hint" id="ma-codeHint">验证码将发送至你填写的 QQ 邮箱（QQ号@qq.com）</div>
            </div>
            <div class="member-apply-widget-form-tip" id="ma-tip"></div>
            <div class="member-apply-widget-modal-footer">
              <button type="button" class="member-apply-widget-btn-secondary" onclick="MemberApplyWidget.close()">取消</button>
              <button type="button" class="member-apply-widget-btn-primary" id="ma-submit" onclick="MemberApplyWidget.submit()">提交申请</button>
            </div>
          </form>
        </div>
      </div>

      <!-- 图形验证码二层弹窗：点「发送验证码」才出现，填对后由后端一次校验并发信。
           和申请下架的安全验证同款：独立 fixed 遮罩 + 卡片，盖在主弹窗之上。 -->
      <div id="ma-captchaSheet" class="maw-captcha-sheet" hidden>
        <div class="maw-captcha-card" role="dialog" aria-modal="true" aria-label="安全验证">
          <h4 class="maw-captcha-title">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"
                 stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"></path>
              <path d="M9 12l2 2 4-4"></path>
            </svg>
            <span>安全验证</span>
          </h4>
          <p class="maw-captcha-desc">请输入图中的字符，验证通过后我们会把验证码发送到你填写的 QQ 邮箱。</p>
          <div class="member-apply-widget-captcha-row">
            <div class="maw-field">
              <input class="member-apply-widget-form-input" id="ma-captchaCode" name="captchaCode" type="text"
                     maxlength="4" autocomplete="off" spellcheck="false" placeholder="输入图中字符" />
              <label class="maw-float-label" for="ma-captchaCode">图形验证码</label>
            </div>
            <button type="button" class="member-apply-widget-captcha-btn" id="ma-captchaRefresh" title="看不清？点击图片刷新" aria-label="点击刷新验证码">
              <img id="ma-captchaImage" alt="图形验证码" width="120" height="40" />
            </button>
          </div>
          <p class="maw-captcha-hint" id="ma-captchaHint">看不清？点击图片刷新</p>
          <p class="maw-captcha-error" id="ma-captchaError" hidden></p>
          <div class="maw-captcha-actions">
            <button type="button" class="member-apply-widget-btn-secondary" id="ma-captchaCancel">取消</button>
            <button type="button" class="member-apply-widget-btn-primary" id="ma-captchaOk">验证并发送</button>
          </div>
        </div>
      </div>
    `;

    const style = `
      <style>
        :root {
          --member-apply-widget-primary: var(--primary, #D13E43);
          --member-apply-widget-primary-light: var(--primary-light, #E8686D);
          --member-apply-widget-bg-primary: var(--bg-primary, #ffffff);
          --member-apply-widget-bg-secondary: var(--bg-secondary, #f9fafb);
          --member-apply-widget-text-primary: var(--text-primary, #111827);
          --member-apply-widget-text-secondary: var(--text-secondary, #4b5563);
          --member-apply-widget-text-tertiary: var(--text-tertiary, #9ca3af);
          --member-apply-widget-border-color: var(--border-color, #e5e7eb);
          --member-apply-widget-radius-sm: 6px;
          --member-apply-widget-radius-md: 8px;
          --member-apply-widget-radius-lg: 12px;
          --member-apply-widget-transition-fast: 150ms cubic-bezier(0.4, 0, 0.2, 1);
          --member-apply-widget-transition-normal: 300ms cubic-bezier(0.4, 0, 0.2, 1);
        }

        .member-apply-widget-modal {
          position: fixed;
          inset: 0;
          background: rgba(0,0,0,0.5);
          z-index: 1000;
          display: none;
          align-items: center;
          justify-content: center;
          padding: 1rem;
        }

        /* 开关动效用 keyframes 而不是 transition：遮罩是从 display:none 变成 flex 的，
           同一帧里改 background-color 没有起始值可插值，transition 不会跑（这就是之前「点了直接出现」的原因）。
           动画不受影响 —— 元素一被显示，动画就自己开始。
           位移 12px、缩到 0.97、280ms：只够让人看清「弹窗是从遮罩层中间浮出来的」，
           幅度再大就成了演示动画。
           淡的是遮罩的 background-color，不是遮罩容器的 opacity —— 面板是它的子元素，
           动 opacity 会把面板一起淡掉，中途能看到背后页面从面板里透出来。 */
        @keyframes member-apply-modal-mask-in {
          from { background-color: rgba(0, 0, 0, 0); }
          to { background-color: rgba(0, 0, 0, 0.5); }
        }
        @keyframes member-apply-modal-box-in {
          from { opacity: 0; transform: translateY(12px) scale(0.97); }
          to { opacity: 1; transform: translateY(0) scale(1); }
        }
        /* 退场比入场快一点：关掉是明确的意图，不需要再慢慢演一遍 */
        @keyframes member-apply-modal-mask-out {
          from { background-color: rgba(0, 0, 0, 0.5); }
          to { background-color: rgba(0, 0, 0, 0); }
        }
        @keyframes member-apply-modal-box-out {
          from { opacity: 1; transform: translateY(0) scale(1); }
          to { opacity: 0; transform: translateY(8px) scale(0.98); }
        }

        .member-apply-widget-modal.is-open {
          display: flex;
          animation: member-apply-modal-mask-in 200ms ease-out both;
        }

        .member-apply-widget-modal.is-open .member-apply-widget-modal-box {
          animation: member-apply-modal-box-in 280ms cubic-bezier(0.22, 0.68, 0.3, 1) both;
        }

        /* 关闭时先播退场，JS 等动画播完再摘掉 is-open */
        .member-apply-widget-modal.is-closing {
          display: flex;
          animation: member-apply-modal-mask-out 160ms ease-in both;
        }

        .member-apply-widget-modal.is-closing .member-apply-widget-modal-box {
          animation: member-apply-modal-box-out 160ms ease-in both;
        }

        /* 系统开了「减少动态效果」：只留淡入淡出，不位移不缩放 */
        @media (prefers-reduced-motion: reduce) {
          .member-apply-widget-modal.is-open,
          .member-apply-widget-modal.is-closing {
            animation-duration: 120ms;
          }
          .member-apply-widget-modal.is-open .member-apply-widget-modal-box,
          .member-apply-widget-modal.is-closing .member-apply-widget-modal-box {
            animation: none;
          }
        }

        .member-apply-widget-modal-box {
          background: var(--member-apply-widget-bg-primary);
          border-radius: var(--member-apply-widget-radius-lg);
          width: 100%;
          max-width: 480px;
          max-height: 90vh;
          overflow-y: auto;
          box-shadow: 0 20px 60px rgba(0,0,0,0.25);
        }

        .member-apply-widget-modal-header {
          display: flex;
          align-items: center;
          justify-content: space-between;
          /* 标题栏原来 0.7rem，压得标题贴着边线。加高一点让标题自己站住 */
          padding: 1.05rem 1.35rem;
          border-bottom: 1px solid var(--member-apply-widget-border-color);
        }

        .member-apply-widget-modal-title {
          font-size: 1.0625rem;
          font-weight: 600;
          color: var(--member-apply-widget-text-primary);
          margin: 0;
        }

        .member-apply-widget-modal-close {
          padding: 4px;
          border: none;
          background: transparent;
          color: var(--member-apply-widget-text-secondary);
          cursor: pointer;
          border-radius: var(--member-apply-widget-radius-sm);
          transition: background var(--member-apply-widget-transition-fast);
        }

        .member-apply-widget-modal-close:hover {
          background: var(--member-apply-widget-bg-secondary);
        }

        .member-apply-widget-modal-form {
          /* 行与行之间 0.8rem→1.15rem、四周 1rem→1.35rem：
             六个字段挤在一个 480 宽的盒子里，原来每组只隔 12.8px，
             标签、输入框、说明文字三段黏成一块，看着喘不上气 */
          padding: 1.3rem 1.35rem 1.35rem;
          display: flex;
          flex-direction: column;
          gap: 1.15rem;
        }

        .member-apply-widget-form-row {
          display: flex;
          flex-wrap: wrap;
          align-items: flex-start;
          column-gap: 0.75rem;
          row-gap: 8px;
        }

        .member-apply-widget-form-row[hidden] {
          display: none;
        }

        .member-apply-widget-captcha-row {
          display: flex;
          align-items: center;
          gap: 8px;
          flex: 1 1 auto;
          min-width: 0;
        }

        .member-apply-widget-captcha-btn {
          flex: 0 0 auto;
          padding: 0;
          border: 1px solid var(--member-apply-widget-border-color);
          border-radius: var(--member-apply-widget-radius-sm);
          background: var(--member-apply-widget-bg-primary);
          line-height: 0;
          cursor: pointer;
        }

        .member-apply-widget-captcha-btn:hover { opacity: 0.88; }

        .member-apply-widget-captcha-btn img {
          display: block;
          /* 原图 132×40，等比放大到 44 高，配 1px 边框凑满 46px 与输入框齐平 */
          width: 145px;
          height: 44px;
        }

        .member-apply-widget-form-label {
          flex: 0 0 88px;
          font-size: 0.8125rem;
          font-weight: 500;
          color: var(--member-apply-widget-text-primary);
          /* 列标题两端对齐：宽度固定 88px，"链接"（2 字）和"学校全称"（4 字）
             都撑满同一列宽，视觉上左边缘与输入框对齐、右边缘也齐平。
             text-align-last 必须单独写 —— justify 默认不处理最后一行，
             而这里的标签全是单行，少了它两字标题不会被拉开。 */
          text-align: justify;
          text-align-last: justify;
          /* 让标签文字落在输入框文字的同一水平线上：输入框上下内距 8px、
             行高继承主题的 1.7 —— 标签照抄这两条就自然对齐，
             比写死 line-height 稳（主题改了行高也不会错位）。
             不用 align-self:center：窄屏下 QQ 链接、验证码那两行会折成
             「输入框 + 按钮」上下两排，居中会让标签飘到两排中间去。 */
          line-height: 1.7;
          /* 与统一后的控件高度 46px 垂直居中：(46 - 22) / 2 */
          margin-top: 12px;
        }

        /* ===== 浮动标签输入框 =====
           空值时 label 落在框内文字位；聚焦或有值时缩小上浮到框顶。
           外层 maw-field 负责定位，input 顶部留白给浮起的 label。 */
        .maw-field {
          position: relative;
          flex: 1 1 auto;
          min-width: 0;
          display: flex;
          align-items: stretch;
        }

        .member-apply-widget-form-row .maw-field > .member-apply-widget-form-input {
          flex: 1 1 auto;
          width: 100%;
          min-width: 0;
        }

        .maw-float-label {
          position: absolute;
          left: 12px;
          top: 50%;
          transform: translateY(-50%);
          transform-origin: left top;
          font-size: 0.875rem;
          color: var(--member-apply-widget-text-tertiary);
          pointer-events: none;
          user-select: none;
          transition: top var(--member-apply-widget-transition-fast),
                      transform var(--member-apply-widget-transition-fast),
                      font-size var(--member-apply-widget-transition-fast),
                      color var(--member-apply-widget-transition-fast);
        }

        /* 主申请表单的浮动标签统一占 4 字符宽（1 汉字约 1em），文字两端对齐。
           限定在 #memberApplyForm 内：安全验证弹窗的「图形验证码」是 5 字，
           不适合 4 字符宽，保持它的自然宽度。
           text-align-last 必须单独写，否则单行标签不会被拉开。 */
        #memberApplyForm .maw-float-label {
          width: 4em;
          text-align: justify;
          text-align-last: justify;
          white-space: nowrap;
        }
        /* 必填星号脱离文字流、统一贴在 4 字符文字区右侧：
           否则「学校全称 *」「账号名称 *」本身 4 字已满 4em，星号会溢出，
           比 2/3 字标签的星号偏右，落在两列而不是一条竖线上。 */
        #memberApplyForm .maw-float-label > .member-apply-widget-form-req {
          position: absolute;
          right: -0.9em;
          top: 0;
        }

        .maw-field:focus-within > .maw-float-label,
        .maw-field > input:not(:placeholder-shown) + .maw-float-label {
          top: 3px;
          transform: translateY(0) scale(0.78);
          color: var(--member-apply-widget-primary);
        }

        /* 统一高度：输入框、下拉 trigger、行内按钮都 46px，观感与尺寸一致 */
        .maw-field > .member-apply-widget-form-input {
          height: 46px;
          padding-top: 18px;
          padding-bottom: 4px;
          line-height: 1.4;
        }

        /* 空值未聚焦时占位文案让位给浮动 label，聚焦后显现为示例。
           不写这条，空值态 label 与 placeholder 会叠在同一行。 */
        .maw-field > .member-apply-widget-form-input::placeholder {
          color: transparent;
          transition: color var(--member-apply-widget-transition-fast);
        }
        .maw-field:focus-within > .member-apply-widget-form-input::placeholder {
          color: var(--member-apply-widget-text-tertiary);
        }

        .member-apply-widget-form-req {
          color: var(--member-apply-widget-primary);
        }

        .member-apply-widget-form-input {
          padding: 8px 12px;
          border: 1px solid var(--member-apply-widget-border-color);
          border-radius: var(--member-apply-widget-radius-sm);
          background: var(--member-apply-widget-bg-primary);
          color: var(--member-apply-widget-text-primary);
          font-size: 0.875rem;
          transition: border-color var(--member-apply-widget-transition-fast);
        }

        .member-apply-widget-form-input:focus {
          outline: none;
          border-color: var(--member-apply-widget-primary);
        }

        .member-apply-widget-form-tip {
          font-size: 0.8125rem;
          min-height: 1.2em;
        }

        .member-apply-widget-form-tip-success {
          color: #16a34a;
        }

        .member-apply-widget-form-tip-error {
          color: var(--member-apply-widget-primary);
        }

        .member-apply-widget-modal-footer {
          display: flex;
          justify-content: flex-end;
          gap: 0.5rem;
          /* 按钮区原来是 0.4rem 紧贴最后一组说明文字，抬到 0.9rem 给收尾留口气 */
          margin-top: 0.9rem;
        }

        .member-apply-widget-btn-primary,
        .member-apply-widget-btn-secondary {
          padding: 8px 16px;
          border-radius: var(--member-apply-widget-radius-sm);
          font-size: 0.875rem;
          font-weight: 500;
          cursor: pointer;
          transition: opacity var(--member-apply-widget-transition-fast);
          border: 1px solid transparent;
        }

        .member-apply-widget-btn-primary {
          background: var(--member-apply-widget-primary);
          color: #fff;
          border-color: var(--member-apply-widget-primary);
        }

        .member-apply-widget-btn-primary:hover {
          opacity: 0.88;
        }

        .member-apply-widget-btn-primary:disabled {
          opacity: 0.6;
          cursor: not-allowed;
        }

        .member-apply-widget-btn-secondary {
          background: transparent;
          color: var(--member-apply-widget-text-secondary);
          border-color: var(--member-apply-widget-border-color);
        }

        .member-apply-widget-btn-secondary:hover {
          background: var(--member-apply-widget-bg-secondary);
        }

        .member-apply-widget-qq-row {
          display: flex;
          gap: 8px;
          align-items: stretch;
          flex: 1 1 auto;
          min-width: 0;
        }

        /* 「QQ 号 + 上传二维码 + 好友链接」合成一步：
           三个入口写在同一个字段组里，用户不必先猜「要不要先填号码」——
           传码或贴链接会把号码填进上面那个框，头像同时带出来。 */
        .member-apply-widget-qq-field {
          /* basis 0 而不是 auto：auto 会拿最长那一行（说明文字）当基准宽度，
             整组被挤到标签下面单独成行 */
          flex: 1 1 0;
          min-width: 0;
          display: flex;
          flex-direction: column;
          gap: 8px;
        }

        .member-apply-widget-qq-field .member-apply-widget-qq-row {
          flex: none;
        }

        /* 说明文字在字段组内部，不再需要为了对齐标签留 100px 缩进。
           选择器写两段是为了压过后面的 .member-apply-widget-form-hint（同权重、位置在后） */
        .member-apply-widget-form-hint.member-apply-widget-qq-hint {
          flex-basis: auto;
          margin-left: 0;
        }


        .member-apply-widget-qq-row .member-apply-widget-form-input {
          flex: 1 1 auto;
          min-width: 0;
        }

        /* 行内次要按钮（上传二维码 / 发送验证码）：描边浅底、只占内容宽，
           不再和底部主提交按钮同为实心主色，避免抢主操作视觉。 */
        .member-apply-widget-btn-mini {
          flex: 0 0 auto;
          display: flex;
          align-items: center;
          justify-content: center;
          height: 46px;
          padding: 0 12px;
          border-radius: var(--member-apply-widget-radius-sm);
          background: var(--member-apply-widget-bg-primary);
          color: var(--member-apply-widget-text-primary);
          border: 1px solid var(--member-apply-widget-border-color);
          font-size: 0.75rem;
          font-weight: 500;
          cursor: pointer;
          white-space: nowrap;
          transition: opacity var(--member-apply-widget-transition-fast);
        }

        .member-apply-widget-btn-mini:hover { opacity: 0.88; }
        .member-apply-widget-btn-mini:disabled { opacity: 0.5; cursor: not-allowed; }

        .member-apply-widget-select {
          position: relative;
          flex: 1 1 auto;
          min-width: 0;
        }

        .member-apply-widget-select-trigger {
          display: flex;
          align-items: center;
          justify-content: space-between;
          gap: 8px;
          width: 100%;
          height: 46px;
          padding: 0 12px;
          border: 1px solid var(--member-apply-widget-border-color);
          border-radius: var(--member-apply-widget-radius-sm);
          background: var(--member-apply-widget-bg-primary);
          color: var(--member-apply-widget-text-primary);
          font-size: 0.875rem;
          cursor: pointer;
          text-align: left;
          transition: border-color var(--member-apply-widget-transition-fast);
        }

        .member-apply-widget-select-trigger:hover { border-color: var(--member-apply-widget-text-tertiary); }
        .member-apply-widget-select-trigger:focus-visible { outline: none; border-color: var(--member-apply-widget-primary); }

        .member-apply-widget-select-trigger.is-open {
          border-color: var(--member-apply-widget-primary);
        }
        .member-apply-widget-select-trigger.is-open svg { transform: rotate(180deg); }
        .member-apply-widget-select-trigger svg { transition: transform var(--member-apply-widget-transition-fast); }

        .member-apply-widget-select-value {
          overflow: hidden;
          text-overflow: ellipsis;
          white-space: nowrap;
        }
        .member-apply-widget-select-value.is-placeholder { color: var(--member-apply-widget-text-tertiary); }

        .member-apply-widget-select-menu {
          position: absolute;
          left: 0;
          right: 0;
          z-index: 10;
          max-height: 200px;
          overflow-y: auto;
          background: var(--member-apply-widget-bg-primary);
          border: 1px solid var(--member-apply-widget-border-color);
          border-radius: var(--member-apply-widget-radius-md);
          box-shadow: 0 8px 24px rgba(0,0,0,0.12);
          padding: 4px;
        }

        .member-apply-widget-select-menu[hidden] { display: none; }

        .member-apply-widget-select-option {
          display: flex;
          align-items: center;
          justify-content: space-between;
          gap: 8px;
          padding: 7px 10px;
          font-size: 0.875rem;
          color: var(--member-apply-widget-text-primary);
          border-radius: var(--member-apply-widget-radius-sm);
          cursor: pointer;
          white-space: nowrap;
          overflow: hidden;
          text-overflow: ellipsis;
        }

        .member-apply-widget-select-option:hover { background: var(--member-apply-widget-bg-secondary); }

        .member-apply-widget-select-option.is-selected {
          color: var(--member-apply-widget-primary);
          background: rgba(var(--member-apply-widget-primary), 0.06);
          font-weight: 500;
        }

        .member-apply-widget-select-group-label {
          padding: 8px 10px 4px;
          font-size: 0.6875rem;
          font-weight: 600;
          letter-spacing: 0.04em;
          color: var(--member-apply-widget-text-tertiary);
        }

        .member-apply-widget-form-hint {
          flex-basis: 100%;
          font-size: 0.75rem;
          color: var(--member-apply-widget-text-tertiary);
          /* 说明文字两行时原来行距 1.4 挤成一坨，放到 1.55 */
          line-height: 1.55;
          /* 列标题已删、输入框撑满整行，提示改为与输入框左对齐，不再首行缩进 */
          margin-left: 0;
        }

        .member-apply-widget-form-hint.is-success { color: #16a34a; }
        .member-apply-widget-form-hint.is-error { color: var(--member-apply-widget-primary); }

        /* 图形验证码二层弹窗：点发送验证码才出现，填对后由后端一次校验并发信。
           挂在 body 上、fixed 盖住整屏（主弹窗的 modal-box 可滚动，若 sheet 放里面会跟着滚）。
           z-index 高于主弹窗 1000，保证盖在其上。 */
        .maw-captcha-sheet {
          position: fixed;
          inset: 0;
          z-index: 1100;
          display: flex;
          align-items: center;
          justify-content: center;
          padding: 1.2rem;
          background: rgba(0, 0, 0, 0.26);
          animation: maw-captcha-sheet-in 200ms ease-out both;
        }
        .maw-captcha-sheet[hidden] { display: none; }
        .maw-captcha-sheet.is-closing { animation: maw-captcha-sheet-out 160ms ease-in both; }
        .maw-captcha-card {
          width: min(360px, 100%);
          padding: 1.35rem 1.35rem 1.1rem;
          border: 1px solid var(--member-apply-widget-border-color);
          border-radius: var(--member-apply-widget-radius-lg);
          background: var(--member-apply-widget-bg-primary);
          box-shadow: 0 20px 60px rgba(0, 0, 0, 0.28), 0 2px 10px rgba(0, 0, 0, 0.08);
          animation: maw-captcha-card-in 300ms cubic-bezier(0.22, 0.68, 0.3, 1) both;
        }
        .maw-captcha-sheet.is-closing .maw-captcha-card { animation: maw-captcha-card-out 160ms ease-in both; }
        .maw-captcha-title {
          display: flex;
          align-items: center;
          gap: 0.5rem;
          margin: 0;
          font-size: 1.0625rem;
          font-weight: 700;
          color: var(--member-apply-widget-text-primary);
        }
        .maw-captcha-title svg { flex: 0 0 auto; color: var(--member-apply-widget-primary); }
        .maw-captcha-desc {
          margin: 0.5rem 0 1rem;
          font-size: 0.8125rem;
          line-height: 1.6;
          color: var(--member-apply-widget-text-secondary);
        }
        .maw-captcha-hint {
          margin: 0.55rem 0 0;
          font-size: 0.75rem;
          line-height: 1.55;
          color: var(--member-apply-widget-text-tertiary);
        }
        .maw-captcha-error {
          margin: 0.55rem 0 0;
          font-size: 0.8125rem;
          color: var(--member-apply-widget-primary);
        }
        .maw-captcha-error[hidden] { display: none; }
        .maw-captcha-actions {
          display: flex;
          justify-content: flex-end;
          gap: 0.5rem;
          margin-top: 1.1rem;
        }
        /* 二层卡片里的图码行：不套主表单的 flex-basis:100% 与 margin-left:100px 说明排版，
           输入框 + 图片并排、等宽铺满 */
        .maw-captcha-card .member-apply-widget-captcha-row { width: 100%; }
        .maw-captcha-card .maw-field { flex: 1 1 auto; min-width: 0; }
        /* input 默认 flex:0 1 auto + 固有宽度，窄卡里会溢出父级 maw-field（父已缩到 186px、input 仍 207px）。
           强制铺满父级并允许收缩，才不会压到右侧图片位。 */
        .maw-captcha-card .maw-field > .member-apply-widget-form-input {
          width: 100%;
          min-width: 0;
          flex: 1 1 auto;
        }
        /* 图片位固定尺寸：验证码图加载失败时 alt 文案不该把按钮撑成一整行 */
        .maw-captcha-card .member-apply-widget-captcha-btn {
          width: 120px;
          height: 46px;
          overflow: hidden;
        }
        .maw-captcha-card .member-apply-widget-captcha-btn img {
          width: 120px;
          height: 44px;
          object-fit: cover;
        }
        @keyframes maw-captcha-sheet-in {
          from { background: rgba(0, 0, 0, 0); }
          to { background: rgba(0, 0, 0, 0.26); }
        }
        @keyframes maw-captcha-sheet-out {
          from { background: rgba(0, 0, 0, 0.26); }
          to { background: rgba(0, 0, 0, 0); }
        }
        @keyframes maw-captcha-card-in {
          from { opacity: 0; transform: translateY(14px) scale(0.96); }
          to { opacity: 1; transform: translateY(0) scale(1); }
        }
        @keyframes maw-captcha-card-out {
          from { opacity: 1; transform: translateY(0) scale(1); }
          to { opacity: 0; transform: translateY(8px) scale(0.98); }
        }
        @media (prefers-reduced-motion: reduce) {
          .maw-captcha-sheet,
          .maw-captcha-sheet.is-closing { animation-duration: 120ms; }
          .maw-captcha-card,
          .maw-captcha-sheet.is-closing .maw-captcha-card { animation: none; transform: none; }
        }

        @media (max-width: 640px) {
          .member-apply-widget-modal-box {
            max-width: 100%;
          }
          /* 上传二维码按钮保持和输入框并排：折到下一行会被 stretch 拉成整行实心块，
             视觉上盖过底部提交按钮。输入框 min-width:0 已能挤出空间。 */
          .member-apply-widget-qq-row {
            flex-direction: row;
          }
          .member-apply-widget-captcha-row {
            flex-direction: column;
            align-items: stretch;
          }
          /* 二层安全验证卡片里的图码行始终是「输入框 + 图片」横排：
             上面的 column 是给主表单的，套到窄卡片里会把图片位拉成整行、alt 文案撑破版。 */
          .maw-captcha-card .member-apply-widget-captcha-row {
            flex-direction: row;
            align-items: center;
          }
          .maw-captcha-card .member-apply-widget-captcha-btn {
            flex: 0 0 auto;
          }
        }

        /* 跟手放大镜：手指按住输入框滑动时浮出，位置由 JS 用 transform 更新。
           与主题端共用 .nucma-input-lens 类名和全局绑定标记，避免重复弹两个。 */
        .nucma-input-lens {
          position: fixed;
          left: 0;
          top: 0;
          z-index: 2147483000;
          width: 264px;
          height: 96px;
          border: 2px solid var(--member-apply-widget-primary, #D13E43);
          border-radius: 14px;
          background: var(--member-apply-widget-bg-primary, #ffffff);
          box-shadow: 0 12px 34px rgba(0,0,0,0.28), 0 2px 8px rgba(0,0,0,0.14);
          opacity: 0;
          visibility: hidden;
          pointer-events: none;
          overflow: hidden;
          transform: translate3d(-9999px, -9999px, 0);
          transition: opacity 0.1s ease, visibility 0.1s ease;
          will-change: transform, opacity;
        }
        .nucma-input-lens.is-visible { opacity: 1; visibility: visible; }
        .nucma-input-lens > canvas { display: block; width: 100%; height: 100%; }
      </style>
    `;

    document.head.insertAdjacentHTML('beforeend', style);
    document.body.insertAdjacentHTML('beforeend', html);

    modal = document.getElementById('memberApplyModal');
    form = document.getElementById('memberApplyForm');
    tip = document.getElementById('ma-tip');
    submitBtn = document.getElementById('ma-submit');
    groupSelect = document.getElementById('ma-groupName');
    groupTrigger = document.getElementById('ma-groupName-trigger');
    groupLabel = document.getElementById('ma-groupName-label');
    groupMenu = document.getElementById('ma-groupName-menu');
    captchaSheet = document.getElementById('ma-captchaSheet');
    captchaImage = document.getElementById('ma-captchaImage');
    captchaInput = document.getElementById('ma-captchaCode');
    captchaHint = document.getElementById('ma-captchaHint');
    captchaError = document.getElementById('ma-captchaError');
    captchaOkBtn = document.getElementById('ma-captchaOk');
    emailCodeRow = document.getElementById('ma-emailCodeRow');
    var captchaRefresh = document.getElementById('ma-captchaRefresh');
    if (captchaRefresh) {
      captchaRefresh.addEventListener('click', function() { loadCaptcha(true); });
    }
    // 二层弹窗：取消/验证并发送/点遮罩关闭；图码框回车等同点「验证并发送」
    var captchaCancel = document.getElementById('ma-captchaCancel');
    if (captchaCancel) captchaCancel.addEventListener('click', function() { closeCaptchaSheet(); });
    if (captchaOkBtn) captchaOkBtn.addEventListener('click', function() { verifyAndSend(); });
    if (captchaSheet) {
      captchaSheet.addEventListener('click', function(e) {
        if (e.target === captchaSheet) closeCaptchaSheet();
      });
    }
    if (captchaInput) {
      captchaInput.addEventListener('keydown', function(e) {
        if (e.key === 'Enter') { e.preventDefault(); verifyAndSend(); }
      });
    }
    emailCodeInput = document.getElementById('ma-emailCode');
    sendCodeBtn = document.getElementById('ma-sendCodeBtn');
    sendCodeText = document.getElementById('ma-sendCodeText');
    codeHint = document.getElementById('ma-codeHint');
    if (sendCodeBtn) {
      sendCodeBtn.addEventListener('click', function() { sendApplyCode(); });
    }
    // 手贴链接时也自动识别：change 管粘贴/回车，blur 管慢慢敲完点走
    var linkInput = document.getElementById('ma-qqFriendLink');
    if (linkInput) {
      // 粘贴「点击链接加我为QQ好友：https://qm.qq.com/q/xxx」这类整段文字时，
      // 等浏览器填完再清洗成纯链接，然后立刻去识别 QQ 号
      linkInput.addEventListener('paste', function() {
        setTimeout(function() {
          var cleaned = extractQqLink(linkInput.value);
          if (cleaned) linkInput.value = cleaned;
          if (cleaned) resolveQqFromLink(cleaned);
        }, 0);
      });
      var tryResolve = function() { resolveQqFromLink(linkInput.value); };
      linkInput.addEventListener('change', tryResolve);
      linkInput.addEventListener('blur', tryResolve);
    }
    if (groupTrigger) {
      groupTrigger.addEventListener('click', function(e) {
        e.stopPropagation();
        toggleGroupMenu();
      });
    }
    document.addEventListener('click', function(e) {
      if (groupMenu && !groupMenu.hidden && !groupMenu.contains(e.target) && groupTrigger && !groupTrigger.contains(e.target)) {
        closeGroupMenu();
      }
    });
  }

  // ===== 自定义下拉：展示层，值与隐藏 <select> 同步 =====
  function toggleGroupMenu() {
    if (!groupMenu) return;
    if (groupMenu.hidden) openGroupMenu();
    else closeGroupMenu();
  }

  function openGroupMenu() {
    if (!groupMenu || !groupTrigger) return;
    // 动态决定展开方向与最大高度：优先在剩余空间更大的一侧展开，且不超出弹窗内容区
    var box = document.querySelector('.member-apply-widget-modal-box');
    var triggerRect = groupTrigger.getBoundingClientRect();
    var boxRect = box ? box.getBoundingClientRect() : null;
    var spaceUp = boxRect ? (triggerRect.top - boxRect.top - 8) : 200;
    var spaceDown = boxRect ? (boxRect.bottom - triggerRect.bottom - 8) : 200;
    var openUp = spaceUp >= spaceDown;
    var maxH = Math.max(120, Math.min(240, openUp ? spaceUp : spaceDown));
    groupMenu.style.bottom = openUp ? 'calc(100% + 4px)' : 'auto';
    groupMenu.style.top = openUp ? 'auto' : 'calc(100% + 4px)';
    groupMenu.style.maxHeight = maxH + 'px';
    groupMenu.hidden = false;
    groupTrigger.classList.add('is-open');
    groupTrigger.setAttribute('aria-expanded', 'true');
  }

  function closeGroupMenu() {
    if (!groupMenu || !groupTrigger) return;
    groupMenu.hidden = true;
    groupTrigger.classList.remove('is-open');
    groupTrigger.setAttribute('aria-expanded', 'false');
  }

  // 分组排序：身份/成员类（官方成员、核心成员）在前，地区类在中，默认/其他在后
  function rankGroup(displayName) {
    var n = (displayName || '').trim();
    if (/官方成员|核心成员|成员$/.test(n) && !/地区$/.test(n)) return 0;
    if (/地区$/.test(n)) return 1;
    if (/默认|其他|未知/.test(n)) return 3;
    return 2;
  }

  function setGroupSelectValue(value) {
    if (!groupSelect) return;
    groupSelect.value = value;
    var text = '';
    if (value) {
      var opt = groupSelect.options[groupSelect.selectedIndex];
      if (opt && opt.value === value) text = opt.textContent || opt.value;
    }
    if (groupLabel) {
      groupLabel.textContent = text || '选择分组';
      groupLabel.classList.toggle('is-placeholder', !text);
    }
    // 同步菜单选中态
    if (groupMenu) {
      var items = groupMenu.querySelectorAll('.member-apply-widget-select-option');
      for (var i = 0; i < items.length; i++) {
        items[i].classList.toggle('is-selected', items[i].getAttribute('data-value') === value);
      }
    }
  }

  function loadGroups() {
    if (groupsLoaded) return;
    fetch(API_BASE + '/membergroups', {
      credentials: 'omit',
      headers: { 'Accept': 'application/json' },
      cache: 'no-store'
    })
      .then(parseJsonResponse)
      .then(function(groups) {
        groupSelect.innerHTML = '';
        if (!groups || groups.length === 0) {
          groupSelect.innerHTML = '<option value="">暂无可申请的分组</option>';
          return;
        }
        // 排序：身份类在前、地区类居中、默认/其他在后
        var sorted = groups.slice().sort(function(a, b) {
          var ra = rankGroup(a.spec && a.spec.displayName);
          var rb = rankGroup(b.spec && b.spec.displayName);
          return ra - rb;
        });
        sorted.forEach(function(g) {
          var displayName = (g.spec && g.spec.displayName) || g.metadata.name;
          var opt = document.createElement('option');
          opt.value = g.metadata.name;
          opt.textContent = displayName;
          groupSelect.appendChild(opt);
        });
        renderGroupMenu(sorted);
        groupsLoaded = true;
      })
      .catch(function(err) {
        groupSelect.innerHTML = '<option value="">分组加载失败</option>';
        showTip('分组列表加载失败：' + err.message, 'error');
      });
  }

  // 渲染自定义下拉面板（带分组标题）
  function renderGroupMenu(groups) {
    if (!groupMenu) return;
    groupMenu.innerHTML = '';
    var lastRank = -1;
    groups.forEach(function(g) {
      var displayName = (g.spec && g.spec.displayName) || g.metadata.name;
      var rank = rankGroup(displayName);
      var groupTitle = rank === 0 ? '成员身份' : (rank === 1 ? '地区' : '其他');
      if (rank !== lastRank) {
        var gl = document.createElement('div');
        gl.className = 'member-apply-widget-select-group-label';
        gl.textContent = groupTitle;
        groupMenu.appendChild(gl);
        lastRank = rank;
      }
      var item = document.createElement('div');
      item.className = 'member-apply-widget-select-option';
      item.setAttribute('data-value', g.metadata.name);
      item.setAttribute('role', 'option');
      item.textContent = displayName;
      item.addEventListener('click', function() {
        setGroupSelectValue(g.metadata.name);
        closeGroupMenu();
        var schoolInput = document.getElementById('ma-school');
        if (schoolInput) schoolInput.focus();
      });
      groupMenu.appendChild(item);
    });
  }

  function setCaptchaHint(msg) {
    if (!captchaHint) return;
    captchaHint.textContent = msg;
  }

  function setCaptchaError(msg) {
    if (!captchaError) return;
    captchaError.hidden = !msg;
    captchaError.textContent = msg || '';
  }

  function applyVerificationConfig(data) {
    var apply = data && data.apply ? data.apply : {};
    emailCodeRequired = apply.emailRequired !== false;
    captchaRequired = emailCodeRequired && apply.captchaRequired !== false;
    if (emailCodeRow) emailCodeRow.hidden = !emailCodeRequired;
    if (!emailCodeRequired && emailCodeInput) emailCodeInput.value = '';
    /* 图形验证码只在点「发送验证码」时才加载：它挡的是发邮件这一步。
       captchaRequired 记下「发码时需要图码」，这里不拉图、不弹安全验证窗。 */
    captchaChallengeId = '';
    if (captchaInput) captchaInput.value = '';
    closeCaptchaSheetImmediate();
    verificationLoaded = true;
  }

  function loadVerificationConfig() {
    verificationPromise = fetch(VERIFY_CONFIG_ENDPOINT, { headers: { 'Accept': 'application/json' } })
      .then(function(resp) { return resp.ok ? resp.json() : null; })
      .then(function(data) { applyVerificationConfig(data); return true; })
      .catch(function() { applyVerificationConfig(null); return true; });
    return verificationPromise;
  }

  /* 二层「安全验证」弹窗：开→清错清输入并聚焦；关→播 170ms 退场再收起。
     退场期间重复关/开要先撤掉定时器，否则上一轮会把新开的窗收掉。 */
  function openCaptchaSheet() {
    if (!captchaSheet) return;
    if (captchaCloseTimer) {
      clearTimeout(captchaCloseTimer);
      captchaCloseTimer = null;
    }
    captchaSheet.classList.remove('is-closing');
    captchaSheet.hidden = false;
    setCaptchaError('');
    if (captchaInput) captchaInput.value = '';
    setTimeout(function() { if (captchaInput) captchaInput.focus(); }, 60);
  }

  function closeCaptchaSheetImmediate() {
    if (!captchaSheet) return;
    if (captchaCloseTimer) {
      clearTimeout(captchaCloseTimer);
      captchaCloseTimer = null;
    }
    captchaSheet.classList.remove('is-closing');
    captchaSheet.hidden = true;
    if (captchaInput) captchaInput.value = '';
    setCaptchaError('');
    captchaChallengeId = '';
  }

  function closeCaptchaSheet() {
    if (!captchaSheet || captchaSheet.hidden) return;
    if (captchaCloseTimer) {
      clearTimeout(captchaCloseTimer);
      captchaCloseTimer = null;
    }
    captchaSheet.classList.add('is-closing');
    captchaCloseTimer = setTimeout(function() {
      closeCaptchaSheetImmediate();
    }, 170);
  }

  // 验证码接口不依赖 Cookie：challengeId 由前端保存并随表单回传，服务端校验后立即失效。
  function loadCaptcha(isRefresh) {
    if (!captchaInput || captchaLoading) return;
    captchaLoading = true;
    if (isRefresh) captchaInput.value = '';
    setCaptchaError('');
    setCaptchaHint('正在获取验证码…');
    fetch(API_BASE + '/membersubmits/-/captcha', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Accept': 'application/json' },
      cache: 'no-store'
    })
      .then(parseJsonResponse)
      .then(function(data) {
        captchaRequired = true;
        captchaChallengeId = (data && data.challengeId) || '';
        if (captchaImage) captchaImage.src = data.image;
        setCaptchaHint('看不清？点击图片刷新。');
      })
      .catch(function(err) {
        captchaChallengeId = '';
        if (captchaImage) captchaImage.removeAttribute('src');
        if (err.status === 403 || err.status === 404 || err.status === 405) {
          // 站点未启用验证码，或服务端版本还没有该接口：关窗退回直接发信
          captchaRequired = false;
          closeCaptchaSheetImmediate();
          return;
        }
        captchaRequired = true;
        setCaptchaError('验证码获取失败：' + err.message + '，请点击图片重试。');
      })
      .finally(function() {
        captchaLoading = false;
      });
  }

  function setCodeHint(msg, type) {
    if (!codeHint) return;
    codeHint.className = 'member-apply-widget-form-hint' + (type ? ' is-' + type : '');
    codeHint.textContent = msg;
  }

  function startCodeCountdown() {
    stopCodeCountdown();
    var left = 60;
    if (sendCodeText) sendCodeText.textContent = left + ' 秒后重发';
    if (sendCodeBtn) sendCodeBtn.disabled = true;
    countdownTimer = setInterval(function() {
      left--;
      if (left <= 0) {
        stopCodeCountdown();
        return;
      }
      if (sendCodeText) sendCodeText.textContent = left + ' 秒后重发';
    }, 1000);
  }

  function stopCodeCountdown() {
    if (countdownTimer) {
      clearInterval(countdownTimer);
      countdownTimer = null;
    }
    if (sendCodeText) sendCodeText.textContent = '发送验证码';
    if (sendCodeBtn) sendCodeBtn.disabled = false;
  }

  /**
   * 点主表单「发送验证码」：QQ 格式 →（有图码要求就弹二层安全验证窗、本次不发信）
   * → 无图码时不弹窗。
   * 开图码时真正的发信挪到 verifyAndSend()：填对图码点「验证并发送」才发，
   * 后端在这一步一次校验图码并发信（图形码一次性，失败必须换一张）。
   */
  async function sendApplyCode() {
    if (codeSending) return;
    // 配置还在路上就先等它落地：否则后台开了图码、这里却因读到默认 false 而直接发信，
    // 等于绕过发码闸门。配置失败时兜底按「邮箱开启 + 图码开启」的最严口径处理。
    if (!verificationLoaded && verificationPromise) {
      codeSending = true;
      try { await verificationPromise; } catch (e) {}
      codeSending = false;
    }
    if (codeSending || !emailCodeRequired) return;
    var qq = form && form.qq ? form.qq.value.trim() : '';
    if (!/^\d{5,12}$/.test(qq)) {
      setCodeHint('请先填写 5-12 位 QQ 号，验证码将发往该号的 QQ 邮箱。', 'error');
      if (form && form.qq) form.qq.focus();
      return;
    }
    if (captchaRequired) {
      openCaptchaSheet();
      loadCaptcha(false);
      return;
    }
    doSendCode('');
  }

  /** 二层安全验证窗里点「验证并发送」/图码框回车：图码非空 → 发信。 */
  function verifyAndSend() {
    if (codeSending) return;
    if (!captchaChallengeId) {
      setCaptchaError('验证码还没加载好，请点击图片重试。');
      return;
    }
    var captchaCode = captchaInput ? captchaInput.value.trim() : '';
    if (!captchaCode) {
      setCaptchaError('请输入图形验证码。');
      if (captchaInput) captchaInput.focus();
      return;
    }
    doSendCode(captchaCode);
  }

  /** 真正发信：图码是发码闸门（一次性、后端校验即消费），邮箱码才是申请凭据。 */
  function doSendCode(captchaCode) {
    if (codeSending) return;
    var qq = form && form.qq ? form.qq.value.trim() : '';
    if (!/^\d{5,12}$/.test(qq)) {
      setCodeHint('请先填写 5-12 位 QQ 号，验证码将发往该号的 QQ 邮箱。', 'error');
      if (form && form.qq) form.qq.focus();
      return;
    }
    codeSending = true;
    if (sendCodeBtn) sendCodeBtn.disabled = true;
    if (captchaOkBtn) captchaOkBtn.disabled = true;
    setCodeHint('正在发送验证码…');
    var codePayload = { qq: qq };
    if (captchaRequired) {
      codePayload.captchaChallengeId = captchaChallengeId;
      codePayload.captchaCode = captchaCode;
    }
    fetch(API_BASE + '/membersubmits/-/send-apply-code', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
      body: JSON.stringify(codePayload)
    })
      .then(parseJsonResponse)
      .then(function(data) {
        emailCodeSent = true;
        setCodeHint((data && data.message) || '验证码已发送，请查收邮件。', 'success');
        closeCaptchaSheet();
        if (emailCodeInput) emailCodeInput.focus();
        startCodeCountdown();
      })
      .catch(function(err) {
        setCodeHint('发送失败：' + err.message, 'error');
        if (captchaRequired) {
          // 图码可能已被消费（后端 verifyChallenge 即作废），失败后一律换一张
          setCaptchaError('发送失败：' + err.message + '，请重新填写图形验证码。');
          loadCaptcha(true);
        }
      })
      .finally(function() {
        codeSending = false;
        if (captchaOkBtn) captchaOkBtn.disabled = false;
        // 倒计时进行中由 startCodeCountdown 接管按钮禁用态
        if (!countdownTimer && sendCodeBtn) sendCodeBtn.disabled = false;
      });
  }

  function showTip(msg, type) {
    if (!tip) return;
    tip.className = 'member-apply-widget-form-tip member-apply-widget-form-tip-' + type;
    tip.textContent = msg;
  }

  function submitForm() {
    if (!form || !form.checkValidity()) {
      if (form) form.reportValidity();
      return;
    }
    // 分组改用自定义下拉，原生 required 校验对隐藏 select 失效，这里手动兜底
    if (!groupSelect || !groupSelect.value) {
      setGroupHint('请选择申请分组', 'error');
      if (groupTrigger) groupTrigger.focus();
      return;
    }

    // 邮箱不再单独填写：QQ 号必填且为 5-12 位数字，邮箱统一推导为 QQ 邮箱。
    var qq = form.qq.value.trim();

    // 贴了链接但没等识别完就点了提交：先自动识别一次，取到号码再继续原来的流程
    var linkValue = form.qqFriendLink.value.trim();
    if (!/^\d{5,12}$/.test(qq) && linkValue && !submitResolved) {
      submitResolved = true;
      setQrHint('', '');
      resolveQqFromLink(linkValue).then(function() { submitForm(); });
      return;
    }

    if (!/^\d{5,12}$/.test(qq)) {
      showTip('请上传二维码或粘贴好友链接自动识别，也可以直接填写 5-12 位 QQ 号。', 'error');
      form.qq.focus();
      return;
    }

    var emailCode = emailCodeInput ? emailCodeInput.value.trim() : '';
    if (emailCodeRequired && !/^\d{6}$/.test(emailCode)) {
      setCodeHint('请填写 6 位验证码（点「发送验证码」获取）。', 'error');
      if (emailCodeInput) emailCodeInput.focus();
      return;
    }

    var payload = {
      displayName: form.displayName.value.trim(),
      email: qq + '@qq.com',
      school: form.school.value.trim(),
      qq: qq,
      qqFriendLink: extractQqLink(form.qqFriendLink.value) || null,
      groupName: form.groupName.value,
      code: emailCode
    };

    submitBtn.disabled = true;
    submitBtn.textContent = '提交中...';
    tip.className = 'member-apply-widget-form-tip';
    tip.textContent = '';

    fetch(API_BASE + '/membersubmits/-/submit', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
      body: JSON.stringify(payload)
    })
      .then(parseJsonResponse)
      .then(function() {
        showTip('申请提交成功，等待管理员审核。', 'success');
        setTimeout(function() { window.MemberApplyWidget.close(); }, 1800);
      })
      .catch(function(err) {
        showTip('提交失败：' + err.message, 'error');
        // 邮箱验证码错误/过期：清空让它重新获取，图码不用动（那是发码环节的事）
        if (/invalid-member-application$/.test(err.problemType || '')) {
          if (emailCodeInput) {
            emailCodeInput.value = '';
            emailCodeInput.focus();
          }
          emailCodeSent = false;
          setCodeHint('验证码未通过校验，请重新发送后填写。', 'error');
        }
      })
      .finally(function() {
        submitBtn.disabled = false;
        submitBtn.textContent = '提交申请';
      });
  }

  function setGroupHint(msg, type) {
    var hint = document.getElementById('ma-groupHint');
    if (hint) {
      hint.className = 'member-apply-widget-form-hint' + (type ? ' is-' + type : '');
      hint.textContent = msg;
    }
    // 任何一处设置分组后，同步自定义下拉的显示与选中态
    if (groupSelect) setGroupSelectValue(groupSelect.value);
  }

  // 地区关键字映射
  var regionKeywords = {
    '北京': ['北京', 'Beijing'],
    '上海': ['上海', 'Shanghai'],
    '广东': ['广东', '广州', '深圳', '东莞', '佛山', '珠海', '汕头', 'Guangdong', 'Guangzhou', 'Shenzhen', 'Foshan', 'Zhuhai'],
    '江苏': ['江苏', '南京', '苏州', '无锡', '常州', 'Jiangsu', 'Nanjing', 'Suzhou', 'Wuxi', 'Changzhou'],
    '浙江': ['浙江', '杭州', '宁波', '温州', 'Zhejiang', 'Hangzhou', 'Ningbo', 'Wenzhou'],
    '山东': ['山东', '济南', '青岛', '曲阜', '潍坊', '烟台', '淄博', '济宁', '泰安', '威海', '日照', '临沂', '德州', '聊城', '滨州', '菏泽', '枣庄', '东营', 'Shandong', 'Jinan', 'Qingdao', 'Qufu', 'Weifang', 'Yantai'],
    '四川': ['四川', '成都', 'Sichuan', 'Chengdu'],
    '湖北': ['湖北', '武汉', 'Hubei', 'Wuhan'],
    '湖南': ['湖南', '长沙', 'Hunan', 'Changsha'],
    '河南': ['河南', '郑州', 'Henan', 'Zhengzhou'],
    '河北': ['河北', '石家庄', 'Hebei', 'Shijiazhuang'],
    '福建': ['福建', '福州', '厦门', '泉州', 'Fujian', 'Fuzhou', 'Xiamen', 'Quanzhou'],
    '陕西': ['陕西', '西安', 'Shaanxi', 'Xi\'an'],
    '辽宁': ['辽宁', '沈阳', '大连', 'Liaoning', 'Shenyang', 'Dalian'],
    '黑龙江': ['黑龙江', '哈尔滨', 'Heilongjiang', 'Harbin'],
    '吉林': ['吉林', '长春', 'Jilin', 'Changchun'],
    '安徽': ['安徽', '合肥', 'Anhui', 'Hefei'],
    '江西': ['江西', '南昌', 'Jiangxi', 'Nanchang'],
    '重庆': ['重庆', 'Chongqing'],
    '天津': ['天津', 'Tianjin'],
    '云南': ['云南', '昆明', 'Yunnan', 'Kunming'],
    '贵州': ['贵州', '贵阳', 'Guizhou', 'Guiyang'],
    '广西': ['广西', '南宁', '桂林', 'Guangxi', 'Nanning', 'Guilin'],
    '海南': ['海南', '海口', 'Hainan', 'Haikou'],
    '内蒙古': ['内蒙古', '呼和浩特', 'Inner Mongolia', 'Hohhot'],
    '新疆': ['新疆', '乌鲁木齐', 'Xinjiang', 'Urumqi'],
    '西藏': ['西藏', '拉萨', 'Tibet', 'Lhasa'],
    '甘肃': ['甘肃', '兰州', 'Gansu', 'Lanzhou'],
    '青海': ['青海', '西宁', 'Qinghai', 'Xining'],
    '宁夏': ['宁夏', '银川', 'Ningxia', 'Yinchuan'],
    '山西': ['山西', '太原', 'Shanxi', 'Taiyuan'],
    '台湾': ['台湾', 'Taiwan'],
    '香港': ['香港', 'Hong Kong', 'HK'],
    '澳门': ['澳门', 'Macau', 'MO']
  };

  /* 院校 → 地区：校名里不含省 / 市 / 县关键词的高校（复旦、东南、同济、南开……）
     只靠上面的 regionKeywords 会被判成 null，落到「其他」分组。
     这里按「具体校名」优先匹配：先查这张表，命中直接返回地区，未命中再回落关键词。
     key 一律用足以唯一识别的校名片段（不用「大学」「学院」这类通用词），
     避免短词抢先命中；含地名的名校（南京大学、武汉大学）也列进来，
     保证「校名关键词」与「院校归属」两条路给出同一个地区。 */
  var schoolRegion = {
    // 上海
    '复旦': '上海', '同济': '上海', '上海交通大学': '上海', '华东师范': '上海',
    '上海财经': '上海', '华东理工': '上海', '东华大学': '上海', '上海大学': '上海', 'fudan': '上海', 'tongji': '上海',
    // 江苏
    '东南大学': '江苏', '南京大学': '江苏', '南京航空': '江苏', '南京理工': '江苏',
    '河海大学': '江苏', '苏州大学': '江苏', '江南大学': '江苏', '中国矿业大学': '江苏',
    'southeast university': '江苏',
    // 浙江
    '浙江大学': '浙江', '宁波大学': '浙江', '温州大学': '浙江', 'zhejiang': '浙江',
    // 安徽
    '中国科学技术大学': '安徽', '中科大': '安徽', '合肥工业': '安徽', '安徽大学': '安徽', 'ustc': '安徽',
    // 湖北
    '武汉大学': '湖北', '华中科技': '湖北', '华中师范': '湖北', '武汉理工': '湖北', 'wuhan': '湖北',
    // 湖南
    '中南大学': '湖南', '湖南大学': '湖南', '湖南师范': '湖南', 'csu': '湖南',
    // 广东
    '中山大学': '广东', '华南理工': '广东', '暨南大学': '广东', '华南师范': '广东', '深圳大学': '广东', 'sun yat-sen': '广东',
    // 四川 / 重庆
    '四川大学': '四川', '电子科技': '四川', '西南交通': '四川', 'sichuan': '四川',
    '重庆大学': '重庆', '西南大学': '重庆', '西南政法': '重庆',
    // 山东
    '山东大学': '山东', '中国海洋大学': '山东', '青岛大学': '山东', '曲阜师范': '山东', 'shandong': '山东',
    // 天津
    '南开': '天津', '天津大学': '天津', 'nankai': '天津',
    // 北京
    '清华': '北京', '北京大学': '北京', '中国人民大学': '北京', '北京师范': '北京',
    '北京航空': '北京', '北京理工': '北京', '中国农业': '北京', '中央民族': '北京',
    '对外经贸': '北京', '中央财经': '北京', '北京邮电': '北京', '北京交通': '北京', 'tsinghua': '北京',
    // 陕西
    '西安交通': '陕西', '西北工业': '陕西', '西安电子': '陕西', '陕西师范': '陕西',
    // 黑龙江 / 吉林 / 辽宁
    '哈尔滨工业': '黑龙江', '哈尔滨工程': '黑龙江', '东北林业': '黑龙江', 'harbin': '黑龙江',
    '吉林大学': '吉林', '东北师范': '吉林', 'jilin': '吉林',
    '大连理工': '辽宁', '东北大学': '辽宁', '辽宁大学': '辽宁', 'dalian': '辽宁',
    // 福建 / 河南 / 河北 / 山西
    '厦门大学': '福建', '福州大学': '福建', '华侨大学': '福建', 'xiamen': '福建',
    '郑州大学': '河南', '河南大学': '河南', 'zhengzhou': '河南',
    '燕山大学': '河北', '河北大学': '河北', '华北电力': '河北',
    '太原理工': '山西', '山西大学': '山西',
    // 甘肃 / 云南 / 贵州 / 广西 / 海南 / 新疆 / 内蒙古
    '兰州大学': '甘肃', 'lanzhou': '甘肃',
    '云南大学': '云南', '昆明理工': '云南', 'yunnan': '云南',
    '贵州大学': '贵州', 'guizhou': '贵州',
    '广西大学': '广西', '桂林电子': '广西', 'guangxi': '广西',
    '海南大学': '海南', 'hainan': '海南',
    '新疆大学': '新疆', 'xinjiang': '新疆',
    '内蒙古大学': '内蒙古', 'inner mongolia': '内蒙古'
  };

  var lastSchoolValue = '';

  function autoSelectGroup() {
    if (!groupSelect || !groupSelect.options || groupSelect.options.length === 0) return;

    var region = null;
    var school = '';
    var name = '';

    var schoolInput = document.getElementById('ma-school');
    if (schoolInput) school = schoolInput.value.trim();

    var nameInput = document.getElementById('ma-displayName');
    if (nameInput) name = nameInput.value.trim();

    // 1. 尝试直接匹配分组名称（学校名或账号名直接匹配分组名）
    if (school || name) {
      for (var i = 0; i < groupSelect.options.length; i++) {
        var option = groupSelect.options[i];
        var gName = (option.textContent || option.value).toLowerCase();
        if (gName === '加载中...' || gName === '暂无可申请的分组') continue;

        if (school && (school.toLowerCase().indexOf(gName) !== -1 || gName.indexOf(school.toLowerCase()) !== -1)) {
          groupSelect.selectedIndex = i;
          setGroupHint('已自动选择分组：' + option.textContent, 'success');
          return;
        }
        if (name && (name.toLowerCase().indexOf(gName) !== -1 || gName.indexOf(name.toLowerCase()) !== -1)) {
          groupSelect.selectedIndex = i;
          setGroupHint('已自动选择分组：' + option.textContent, 'success');
          return;
        }
      }
    }

    // 2. 从学校名称判断地区
    if (!region && school) {
      region = detectRegion(school);
    }

    // 3. 从账号名称判断地区
    if (!region && name) {
      region = detectRegion(name);
    }

    // 4. 如果检测到地区，自动选择对应的分组
    if (region) {
      if (selectGroupByRegion(region)) return;
    }

    // 5. 如果都没匹配上，尝试选择"其他"、"全国"、"默认"或第一个有效分组
    for (var j = 0; j < groupSelect.options.length; j++) {
      var opt = groupSelect.options[j];
      var optName = (opt.textContent || opt.value).toLowerCase();
      if (optName.indexOf('其他') !== -1 || optName.indexOf('全国') !== -1 || optName.indexOf('默认') !== -1 || optName.indexOf('未知') !== -1) {
        groupSelect.selectedIndex = j;
        setGroupHint('已自动选择分组：' + opt.textContent, 'success');
        return;
      }
    }

    // 兜底：如果没选上，默认选第一个
    if (groupSelect.selectedIndex === -1 && groupSelect.options.length > 0) {
      groupSelect.selectedIndex = 0;
      setGroupHint('已自动选择分组：' + groupSelect.options[0].textContent, 'success');
    }
  }

  // 监听学校输入变化，自动选择分组
  function setupSchoolListener() {
    var schoolInput = document.getElementById('ma-school');
    if (!schoolInput) return;

    // 防抖，避免频繁触发
    var debounceTimer = null;
    schoolInput.addEventListener('input', function() {
      var value = this.value.trim();
      if (value === lastSchoolValue) return;
      lastSchoolValue = value;

      clearTimeout(debounceTimer);
      debounceTimer = setTimeout(function() {
        if (value && value.length >= 2) {
          autoSelectGroup();
        }
      }, 500);
    });
  }

  function detectRegion(text) {
    text = text.toLowerCase();
    // 1. 地名关键词优先：含地名的院校（南京大学、武汉大学、杭州电子科技大学……）
    //    靠地名就能正确归属，必须先判，免得被院校表里的通用片段误伤
    //    （例如「电子科技」会把杭州电子科技大学错判成四川）。
    for (var regionName in regionKeywords) {
      var keywords = regionKeywords[regionName];
      for (var i = 0; i < keywords.length; i++) {
        if (text.indexOf(keywords[i].toLowerCase()) !== -1) {
          return regionName;
        }
      }
    }
    // 2. 院校归属兜底：复旦、东南、同济、南开这类校名不含地名的名校，
    //    地名那一步认不出来，只能靠这张表，否则会漏到「其他」分组。
    for (var school in schoolRegion) {
      if (text.indexOf(school) !== -1) {
        return schoolRegion[school];
      }
    }
    return null;
  }

  function selectGroupByRegion(region) {
    for (var i = 0; i < groupSelect.options.length; i++) {
      var option = groupSelect.options[i];
      var groupName = option.textContent || option.value;
      groupName = groupName.toLowerCase();
      var regionLower = region.toLowerCase();

      // 检查分组名是否包含地区名
      if (groupName.indexOf(regionLower) !== -1) {
        groupSelect.selectedIndex = i;
        setGroupHint('已自动选择分组：' + option.textContent, 'success');
        return true;
      }
    }
    return false;
  }

  // ===== 二维码解析（上传图片自动识别 QQ 好友链接） =====
  var jsQrPromise = null;

  function loadJsQR(callback) {
    if (window.jsQR) { callback(window.jsQR); return; }
    if (!jsQrPromise) {
      jsQrPromise = new Promise(function(resolve) {
        var s = document.createElement('script');
        s.src = new URL('vendor/jsQR.js', WIDGET_ASSET_BASE).href;
        s.dataset.memberJsqr = 'true';
        s.onload = function() { resolve(window.jsQR || null); };
        s.onerror = function() {
          jsQrPromise = null;
          resolve(null);
        };
        document.head.appendChild(s);
      });
    }
    jsQrPromise.then(callback);
  }

  /* ---- 解码：jsQR 只认「方方正正、黑白、带静区」的码 ----
     QQ 的二维码是蓝色的，深色模式下截图还是反相（白码深底），圆点/圆角风格的更认不出来 ——
     原图直接丢给 jsQR 会稳定返回 null，这就是「未识别到二维码」的来源。
     按「越轻越好」的顺序依次试，命中就停（干净黑码第 1 步就中，没有额外开销）：
       1 原图                干净黑码、已经规整过的图
       2 灰度 + 拉伸          彩色（QQ 蓝）、反相（深色底白码）靠这一步
       3 Otsu 二值           低对比、灰底、渐变背景
       4 3x + 模糊 + 二值     模块边缘发虚（被转发/压缩过、缩小过的图）
       5 8x + 模糊 + 二值     圆点风格；只在短边 ≤ 400 时跑，否则像素量爆炸 */
  var QR_MAX_SIDE = 1600;

  function qrBaseCanvas(img) {
    var w = img.naturalWidth || img.width;
    var h = img.naturalHeight || img.height;
    if (!w || !h) return null;
    var k = Math.min(1, QR_MAX_SIDE / Math.max(w, h));
    var canvas = document.createElement('canvas');
    canvas.width = Math.max(1, Math.round(w * k));
    canvas.height = Math.max(1, Math.round(h * k));
    var ctx = canvas.getContext('2d');
    if (k < 1) ctx.imageSmoothingQuality = 'high';
    ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
    return canvas;
  }

  function qrGrayStretch(data) {
    var a = data.data;
    var min = 255;
    var max = 0;
    var i;
    var g;
    for (i = 0; i < a.length; i += 4) {
      g = (a[i] * 299 + a[i + 1] * 587 + a[i + 2] * 114) / 1000;
      if (g < min) min = g;
      if (g > max) max = g;
    }
    var span = (max - min) || 1;
    for (i = 0; i < a.length; i += 4) {
      g = (a[i] * 299 + a[i + 1] * 587 + a[i + 2] * 114) / 1000;
      g = (g - min) * 255 / span;
      a[i] = a[i + 1] = a[i + 2] = g;
    }
    return data;
  }

  /* Otsu：按直方图找类间方差最大的阈值，比固定阈值抗「灰底」「渐变」 */
  function qrOtsu(data) {
    var a = data.data;
    var total = a.length / 4;
    var hist = new Array(256);
    var i;
    for (i = 0; i < 256; i++) hist[i] = 0;
    for (i = 0; i < a.length; i += 4) {
      var g = Math.round((a[i] * 299 + a[i + 1] * 587 + a[i + 2] * 114) / 1000);
      a[i] = a[i + 1] = a[i + 2] = g;
      hist[g]++;
    }
    var sum = 0;
    for (i = 0; i < 256; i++) sum += i * hist[i];
    var sumB = 0;
    var wB = 0;
    var maxVar = 0;
    var thr = 127;
    for (i = 0; i < 256; i++) {
      wB += hist[i];
      if (!wB) continue;
      var wF = total - wB;
      if (!wF) break;
      sumB += i * hist[i];
      var mB = sumB / wB;
      var mF = (sum - sumB) / wF;
      var v = wB * wF * (mB - mF) * (mB - mF);
      if (v > maxVar) { maxVar = v; thr = i; }
    }
    for (i = 0; i < a.length; i += 4) {
      var b = a[i] > thr ? 255 : 0;
      a[i] = a[i + 1] = a[i + 2] = b;
    }
    return data;
  }

  function qrDraw(canvas, filter) {
    var out = document.createElement('canvas');
    out.width = canvas.width;
    out.height = canvas.height;
    var ctx = out.getContext('2d');
    if (filter) ctx.filter = filter;
    ctx.drawImage(canvas, 0, 0);
    /* 不清掉 filter：后面还要 getImageData，某些实现会把 filter 带进采样 */
    ctx.filter = 'none';
    return out;
  }

  function qrScale(canvas, k) {
    var out = document.createElement('canvas');
    out.width = Math.round(canvas.width * k);
    out.height = Math.round(canvas.height * k);
    var ctx = out.getContext('2d');
    /* 放大时关掉插值：放大要的是「把方块撑大」，不是「糊出一层灰边」 */
    ctx.imageSmoothingEnabled = false;
    ctx.drawImage(canvas, 0, 0, out.width, out.height);
    return out;
  }

  function qrTry(jsQR, canvas) {
    if (!canvas) return null;
    try {
      var ctx = canvas.getContext('2d');
      var data = ctx.getImageData(0, 0, canvas.width, canvas.height);
      /* attemptBoth：深色模式下截的码是反相的（白码深底），只认正相会全部落空 */
      var code = jsQR(data.data, data.width, data.height, { inversionAttempts: 'attemptBoth' });
      return code && code.data ? code : null;
    } catch (err) {
      return null;
    }
  }

  /* 非白二值化：QQ 分享名片那种艺术二维码把模块画成浅紫/浅蓝圆点，
     灰度在 176~205 之间，比 138 的亮度阈值亮得多，会被整片判成白底。
     这里只在「接近纯白」时留白，其余一律当模块；对普通黑白码等价于亮度阈值。 */
  function qrNonWhite(data) {
    var a = data.data;
    for (var i = 0; i < a.length; i += 4) {
      var value = a[i] > 230 && a[i + 1] > 230 && a[i + 2] > 230 ? 255 : 0;
      a[i] = a[i + 1] = a[i + 2] = value;
    }
    return data;
  }

  /* 色度二值化：按饱和度而不是亮度判模块，专治同一张码里模块是渐变色的情况
     （紫→蓝亮度差 30，单靠亮度会切丢一半）。只认彩色，放最后当兜底。 */
  function qrChroma(data) {
    var a = data.data;
    for (var i = 0; i < a.length; i += 4) {
      var max = Math.max(a[i], a[i + 1], a[i + 2]);
      var min = Math.min(a[i], a[i + 1], a[i + 2]);
      var value = max - min > 20 ? 0 : 255;
      a[i] = a[i + 1] = a[i + 2] = value;
    }
    return data;
  }

  function qrWithData(canvas, data) {    var out = document.createElement('canvas');
    out.width = canvas.width;
    out.height = canvas.height;
    out.getContext('2d').putImageData(data, 0, 0);
    return out;
  }

  function qrResample(canvas, k) {
    if (k === 1) return canvas;
    var out = document.createElement('canvas');
    out.width = Math.max(1, Math.round(canvas.width * k));
    out.height = Math.max(1, Math.round(canvas.height * k));
    var ctx = out.getContext('2d');
    ctx.imageSmoothingQuality = 'high';
    ctx.drawImage(canvas, 0, 0, out.width, out.height);
    return out;
  }

  function decodeQr(jsQR, img) {
    var base = qrBaseCanvas(img);
    if (!base) return null;

    /* 手机截图里的二维码常常只占画面一小块：整图缩一档，码的相对尺寸就变大了，
       jsQR 的定位图案更容易命中（这是主题侧补全链接那套验证过的做法） */
    var scales = [1, 0.62, 0.4];
    var s;
    var i;
    for (s = 0; s < scales.length; s++) {
      var view = qrResample(base, scales[s]);
      var code = qrTry(jsQR, view);
      if (code) return code;

      var ctx = view.getContext('2d');
      var raw = ctx.getImageData(0, 0, view.width, view.height);
      var pixels = new Uint8ClampedArray(raw.data);

      code = qrTry(jsQR, qrWithData(view, qrGrayStretch(new ImageData(new Uint8ClampedArray(pixels), raw.width, raw.height))));
      if (code) return code;

      /* 浅色艺术码（QQ 分享名片的浅紫/浅蓝圆点）：亮度阈值救不回来，
         改用「只把接近纯白当底」和「按饱和度判模块」两档 —— 与主题侧补全链接同一套写法 */
      code = qrTry(jsQR, qrWithData(view, qrNonWhite(new ImageData(new Uint8ClampedArray(pixels), raw.width, raw.height))));
      if (code) return code;

      code = qrTry(jsQR, qrWithData(view, qrChroma(new ImageData(new Uint8ClampedArray(pixels), raw.width, raw.height))));
      if (code) return code;

      /* Otsu 只用最小的那一档跑一次就够了：它对分辨率不敏感，但很贵 */
      if (s === scales.length - 1) {
        code = qrTry(jsQR, qrWithData(view, qrOtsu(new ImageData(new Uint8ClampedArray(pixels), raw.width, raw.height))));
        if (code) return code;
      }
    }

    /* 模块边缘发虚（被转发压缩过、或截图里码很小）：放大 + 轻微模糊 + 二值。
       放大很吃内存（1600² 的图放 3 倍就是 4800²），所以只对短边 ≤ 800 的图跑 */
    if (Math.min(base.width, base.height) <= 800) {
      var soft = qrScale(qrDraw(base, 'blur(1.2px)'), 3);
      var softCode = qrTry(jsQR, qrWithData(soft, qrOtsu(soft.getContext('2d').getImageData(0, 0, soft.width, soft.height))));
      if (softCode) return softCode;
    }

    /* 圆点风格：点之间是断开的，得先糊到一起再二值；8 倍只在短边 ≤ 300 时做，否则像素量爆炸 */
    if (Math.min(base.width, base.height) <= 300) {
      var dotted = qrScale(qrDraw(base, 'blur(3px)'), 8);
      var dotCode = qrTry(jsQR, qrWithData(dotted, qrOtsu(dotted.getContext('2d').getImageData(0, 0, dotted.width, dotted.height))));
      if (dotCode) return dotCode;
    }
    return null;
  }

  /* ===== QQ 好友链接 / 二维码 → 自动填 QQ 号 =====
     二维码里只有加密 token，号码由服务端跟一次 qm.qq.com 跳转取回。
     识别成功就静默填进 QQ 号输入框：不弹提示、不预览头像。 */
  var qqAutoFilled = '';        // 上次自动填进去的号：用户改过就不覆盖
  var resolvedLink = '';        // 已识别过的链接，避免 blur/change 重复打接口
  var pendingResolve = null;    // 识别中的请求，重复触发时共用同一个
  var submitResolved = false;   // 提交时只自动识别一次，防来回递归

  /* 说明行平时是空的（不写引导文案），只在「识别不出来」时才出现，告诉用户还得手填 */
  function setQrHint(message, state) {
    var hint = document.getElementById('ma-qrHint');
    if (!hint) return;
    if (!message) {
      hint.hidden = true;
      hint.textContent = '';
      return;
    }
    hint.className = 'member-apply-widget-form-hint member-apply-widget-qq-hint'
      + (state ? ' ' + state : '');
    hint.textContent = message;
    hint.hidden = false;
  }

  function applyResolvedQq(qq) {
    var qqInput = document.getElementById('ma-qq');
    if (!qqInput) return;
    var current = qqInput.value.replace(/\s/g, '');
    // 只在空着、或上次也是自动填的时候写入，别把用户手敲的号码改掉
    if (!current || current === qqAutoFilled) {
      qqInput.value = qq;
      qqAutoFilled = qq;
    }
  }

  /* 加好友时常整段复制「点击链接加我为QQ好友：\nhttps://qm.qq.com/q/xxxx」，
     这里只留链接本身：中文说明、换行、行尾标点全部丢掉；
     没写协议的自动补 https://，因为服务端只跟 qm.qq.com。 */
  function extractQqLink(text) {
    var raw = (text || '').replace(/[\u3000\s]+/g, ' ');
    var m = raw.match(/(?:https?:\/\/)?(?:qm|wpa)\.qq\.com\/[^\s"'<>，。、；：！？（）【】「」『』《》]+/i);
    if (!m) return '';
    var url = m[0].replace(/[.,;:!?)\]}>'"、，。；：！？）】」』》]+$/, '');
    if (!/^https?:\/\//i.test(url)) url = 'https://' + url;
    return url.replace(/^http:\/\//i, 'https://');
  }

  function resolveQqFromLink(link) {
    var value = extractQqLink(link) || (link || '').trim();
    if (!value || !/^https:\/\/(?:qm|wpa)\.qq\.com\//i.test(value)) return Promise.resolve(null);
    // 贴进来的是整段中文时，把输入框也换成干净的链接，否则用户会以为自己填错了
    var linkInput = document.getElementById('ma-qqFriendLink');
    if (linkInput && linkInput.value.trim() !== value) linkInput.value = value;
    if (pendingResolve) return pendingResolve;
    if (value === resolvedLink) {
      var filled = document.getElementById('ma-qq');
      return Promise.resolve(filled && filled.value.trim() ? filled.value.trim() : null);
    }

    pendingResolve = fetch(API_BASE + '/membersubmits/-/resolve-qq', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
      body: JSON.stringify({ link: value })
    })
      .then(parseJsonResponse)
      .then(function(data) {
        if (data && data.qq) {
          resolvedLink = value;
          applyResolvedQq(data.qq);
          setQrHint('', '');
          return data.qq;
        }
        setQrHint('没能从这条链接识别出 QQ 号，请手动填写。', 'is-error');
        return null;
      })
      .catch(function() {
        setQrHint('链接识别失败，请手动填写 QQ 号。', 'is-error');
        return null;
      })
      .then(function(result) {
        pendingResolve = null;
        return result;
      });
    return pendingResolve;
  }

  function parseQrCode(input) {
    var file = input.files && input.files[0];
    if (!file) return;
    var linkInput = document.getElementById('ma-qqFriendLink');
    setQrHint('', '');

    loadJsQR(function(jsQR) {
      if (!jsQR) {
        setQrHint('二维码解析库加载失败，请手动填写 QQ 号。', 'is-error');
        input.value = '';
        return;
      }

      var reader = new FileReader();
      reader.onerror = function() {
        setQrHint('图片读取失败，请换一张图片或手动填写 QQ 号。', 'is-error');
        input.value = '';
      };
      reader.onload = function(e) {
        var img = new Image();
        img.onerror = function() {
          setQrHint('这张图片打不开（可能是 HEIC 等浏览器不支持的格式），请手动填写 QQ 号。', 'is-error');
          input.value = '';
        };
        img.onload = function() {
          var code = decodeQr(jsQR, img);
          if (code) {
            if (linkInput) linkInput.value = code.data;
            // 解析成功不写提示，直接把号码填进 QQ 号框
            setQrHint('', '');
            resolveQqFromLink(code.data).then(function(qq) {
              if (!qq && !/^https:\/\/qm\.qq\.com\//i.test(code.data)) {
                setQrHint('这张码不是 QQ 加好友码，请手动填写 QQ 号。', 'is-error');
              }
            });
          } else {
            setQrHint('未识别到二维码内容，请换一张更清晰的截图，或手动填写 QQ 号。', 'is-error');
          }
          input.value = '';
        };
        img.src = e.target.result;
      };
      reader.readAsDataURL(file);
    });
  }

  window.MemberApplyWidget = {
    open: function() {
      if (!modal) createModal();
      if (form) form.reset();
      if (tip) {
        tip.className = 'member-apply-widget-form-tip';
        tip.textContent = '';
      }
      setGroupHint('', '');
      // 上一次的识别状态不能带进新表单：号码、链接一起清
      qqAutoFilled = '';
      resolvedLink = '';
      pendingResolve = null;
      submitResolved = false;
      setQrHint('', '');
      captchaChallengeId = '';
      captchaRequired = false;
      emailCodeRequired = true;
      verificationLoaded = false;
      closeCaptchaSheetImmediate();
      if (emailCodeRow) emailCodeRow.hidden = false;
      emailCodeSent = false;
      stopCodeCountdown();
      setCodeHint('验证码将发送至你填写的 QQ 邮箱（QQ号@qq.com）');
      // 上一轮退场还没播完就被重新打开：取消收尾，直接从当前状态重新入场
      if (closeTimer) {
        clearTimeout(closeTimer);
        closeTimer = null;
      }
      modal.classList.remove('is-closing');
      modal.classList.add('is-open');
      document.body.style.overflow = 'hidden';
      loadGroups();
      loadVerificationConfig();
      setupSchoolListener(); // 设置学校输入监听
    },

    close: function() {
      if (!modal) return;
      // 安全验证窗开着时，先关它再关主弹窗（否则两层一起消失，用户没看清关的是哪层）
      if (captchaSheet && !captchaSheet.hidden) closeCaptchaSheetImmediate();
      // 已经在关的过程里就别再排一次：点遮罩、按 Esc、点关闭按钮可能同一轮都触发
      if (closeTimer || !modal.classList.contains('is-open')) {
        return;
      }
      modal.classList.remove('is-open');
      modal.classList.add('is-closing');
      // 先播退场再真正收起；页面滚动锁定也留到这一刻再放开，否则遮罩淡出的同时底页会跟着回弹。
      // 200ms 而不是贴着动画的 160ms：动画是加类后下一帧才开始跑的，
      // 卡 170ms 会在透明度还剩 0.1 时就把元素 display:none，最后一下变成「跳掉」而不是淡完
      closeTimer = setTimeout(function() {
        modal.classList.remove('is-closing');
        document.body.style.overflow = '';
        closeTimer = null;
        stopCodeCountdown();
      }, 200);
    },

    submit: function() {
      submitForm();
    },

    parseQrCode: parseQrCode,
    autoSelectGroup: autoSelectGroup
  };

  document.addEventListener('keydown', function(e) {
    if (e.key !== 'Escape') return;
    // ESC 先关最上层：安全验证窗开着时只关它，别一下把整个申请弹窗收掉
    if (captchaSheet && !captchaSheet.hidden) { closeCaptchaSheet(); return; }
    if (modal && modal.classList.contains('is-open')) {
      window.MemberApplyWidget.close();
    }
  });

  // ===== 移动端输入框跟手放大镜 =====
  // 主题 main.js 也带同款实现，两端共用 window.__nucmaInputMagnifierReady；
  // 谁先加载谁绑定，且都是 document 级事件委托，覆盖 widget 弹窗内的输入框。
  (function initInputMagnifier() {
    if (window.__nucmaInputMagnifierReady) return;
    window.__nucmaInputMagnifierReady = true;

    var LENS_W = 264, LENS_H = 96, ZOOM = 2;
    var lens = null, ctx = null, state = null, lastPoint = null, raf = 0;

    function isTextControl(el) {
      if (!el || el.nodeType !== 1) return false;
      if (el.tagName !== 'INPUT' && el.tagName !== 'TEXTAREA') return false;
      if (el.disabled || el.readOnly) return false;
      var type = (el.type || 'text').toLowerCase();
      if (type === 'hidden' || type === 'checkbox' || type === 'radio' ||
          type === 'file' || type === 'range' || type === 'color' ||
          type === 'submit' || type === 'button' || type === 'reset' || type === 'image') return false;
      return true;
    }
    function fontOf(input, size) {
      var cs = window.getComputedStyle(input);
      return cs.fontStyle + ' ' + cs.fontWeight + ' ' + size + 'px ' + cs.fontFamily;
    }
    function ensureLens() {
      if (lens) return;
      lens = document.createElement('div');
      lens.className = 'nucma-input-lens';
      lens.setAttribute('aria-hidden', 'true');
      var canvas = document.createElement('canvas');
      lens.appendChild(canvas);
      (document.body || document.documentElement).appendChild(lens);
      ctx = canvas.getContext('2d');
      var dpr = Math.min(window.devicePixelRatio || 1, 3);
      canvas.width = Math.round(LENS_W * dpr);
      canvas.height = Math.round(LENS_H * dpr);
      canvas.style.width = LENS_W + 'px';
      canvas.style.height = LENS_H + 'px';
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    }
    function locate(input, x, y) {
      var cs = window.getComputedStyle(input);
      var rect = input.getBoundingClientRect();
      var fontPx = parseFloat(cs.fontSize) || 16;
      ctx.font = fontOf(input, fontPx);
      var borderL = parseFloat(cs.borderLeftWidth) || 0;
      var borderT = parseFloat(cs.borderTopWidth) || 0;
      var borderR = parseFloat(cs.borderRightWidth) || 0;
      var padL = parseFloat(cs.paddingLeft) || 0;
      var padT = parseFloat(cs.paddingTop) || 0;
      var padR = parseFloat(cs.paddingRight) || 0;
      var text = input.value || '';
      if (input.tagName === 'TEXTAREA') {
        var lhRaw = parseFloat(cs.lineHeight);
        var lineH = isFinite(lhRaw) && lhRaw > 0 ? lhRaw : fontPx * 1.5;
        var localY = y - rect.top - borderT - padT + (input.scrollTop || 0);
        var lines = text.split('\n');
        var line = Math.floor(localY / lineH);
        line = Math.max(0, Math.min(lines.length - 1, line));
        text = lines[line] || '';
      }
      var contentW = (input.clientWidth || rect.width) - borderL - borderR - padL - padR;
      var textW = ctx.measureText(text).width;
      var originX = rect.left + borderL + padL;
      if (cs.textAlign === 'right' || cs.textAlign === 'end') originX += Math.max(0, contentW - textW);
      else if (cs.textAlign === 'center') originX += Math.max(0, (contentW - textW) / 2);
      var localX = x - originX + (input.scrollLeft || 0);
      var chars = Array.from(text);
      var idx = 0, acc = 0;
      for (var i = 0; i < chars.length; i++) {
        var w = ctx.measureText(chars[i]).width;
        if (acc + w / 2 >= localX) { idx = i; break; }
        acc += w; idx = i + 1;
      }
      return { input: input, chars: chars, index: idx, fontPx: fontPx, color: cs.color };
    }
    function render(x, y) {
      if (!state || !ctx) return;
      ctx.clearRect(0, 0, LENS_W, LENS_H);
      ctx.font = fontOf(state.input, state.fontPx * ZOOM);
      ctx.fillStyle = state.color || '#111';
      ctx.textBaseline = 'middle';
      ctx.textAlign = 'left';
      var cx = LENS_W / 2;
      var beforeW = ctx.measureText(state.chars.slice(0, state.index).join('')).width;
      ctx.fillText(state.chars.join(''), cx - beforeW, LENS_H / 2 + 1);
      var rootCs = window.getComputedStyle(document.documentElement);
      var accent = rootCs.getPropertyValue('--primary').trim() || '#D13E43';
      ctx.strokeStyle = accent;
      ctx.lineWidth = 2;
      ctx.beginPath();
      ctx.moveTo(cx, 12);
      ctx.lineTo(cx, LENS_H - 12);
      ctx.stroke();
      var left = Math.max(8, Math.min(window.innerWidth - LENS_W - 8, x - LENS_W / 2));
      var top = y - LENS_H - 24;
      if (top < 8) top = y + 28;
      lens.style.transform = 'translate3d(' + left + 'px,' + top + 'px,0)';
      lens.classList.add('is-visible');
    }
    function update() {
      if (!state || !lastPoint) return;
      state = locate(state.input, lastPoint.x, lastPoint.y);
      render(lastPoint.x, lastPoint.y);
    }
    function hide() {
      state = null; lastPoint = null;
      if (raf) { window.cancelAnimationFrame(raf); raf = 0; }
      if (lens) lens.classList.remove('is-visible');
    }
    function onStart(e) {
      var t = e.touches && e.touches[0];
      if (!t) return;
      var el = document.elementFromPoint(t.clientX, t.clientY);
      if (!isTextControl(el)) { hide(); return; }
      ensureLens();
      state = { input: el };
      lastPoint = { x: t.clientX, y: t.clientY };
      update();
    }
    function onMove(e) {
      if (!state) return;
      var t = e.touches && e.touches[0];
      if (!t) return;
      lastPoint = { x: t.clientX, y: t.clientY };
      if (raf) return;
      raf = window.requestAnimationFrame(function() { raf = 0; update(); });
    }
    var opts = { passive: true, capture: true };
    document.addEventListener('touchstart', onStart, opts);
    document.addEventListener('touchmove', onMove, opts);
    document.addEventListener('touchend', hide, opts);
    document.addEventListener('touchcancel', hide, opts);
    window.addEventListener('blur', hide);
  })();

})(window);
