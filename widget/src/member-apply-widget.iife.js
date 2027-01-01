/**
 * Member Apply Widget - 成员申请弹窗组件
 * 使用方式: MemberApplyWidget.open()
 *
 * 依赖插件: PluginMembers
 * API 端点: /apis/api.member.plugin.halo.run/v1alpha1
 */

(function(window) {
  'use strict';

  // 单例守卫：脚本被重复注入时直接跳过，避免重复挂 document 监听和重复创建弹窗
  if (window.MemberApplyWidget && window.MemberApplyWidget.__mawInstalled) {
    return;
  }

  const API_BASE = '/apis/api.member.plugin.halo.run/v1alpha1';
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
  let testPreviewSubmit = false;
  let nameRowCollapsed = false;
  let dwCtrl = null;
  let dwStage = null;
  let dwContent = null;
  let dwRevealed = null;
  let dwRevealedState = false;
  let applySuccessEl = null;
  let verifyHeaderEl = null;
  let successCloseTimer = null;
  let successTickTimer = null;
  let dwBoxMorphTimer = null;
  let captchaRow = null;
  let captchaImage = null;
  let captchaInput = null;
  let officialPrefix = '';
  let captchaHint = null;
  let captchaChallengeId = '';
  let captchaRequired = false;
  let captchaLoading = false;
  // 第二步的邮箱验证码视图
  let verifyView = null;
  let verifyEmailEl = null;
  let verifyTip = null;
  let emailInput = null;
  // main 后端改成「先 send-apply-code 发码，再 submit 带邮箱码提交」，没有 applyToken；
  // 这里用 applyToken 暂存刚填的 QQ 号，pendingPayload 暂存表单内容。
  let applyToken = '';
  let pendingPayload = null;
  let verifyCaptchaRow = null;
  let verifyCaptchaInput = null;
  let verifyCaptchaImg = null;
  let verifyCaptchaId = '';
  let resendBtn = null;
  let confirmBtn = null;
  let backBtn = null;
  let verifyFooter = null;
  let resendTimer = null;
  let verifying = false;

  function createModal() {
    const html = `
      <div id="memberApplyModal" class="member-apply-widget-modal">
        <div class="member-apply-widget-modal-box" role="dialog" aria-modal="true" aria-labelledby="memberApplyTitle">
          <button type="button" class="member-apply-widget-modal-close" data-dw-skip aria-label="关闭">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round">
              <path d="M18 6 6 18M6 6l12 12"></path>
            </svg>
          </button>
          <div class="maw-dw-stage" data-distortion-wave>
          <div class="maw-dw-layer maw-dw-content" data-dw-layer="content">
          <div class="member-apply-widget-modal-header">
            <span class="member-apply-widget-modal-icon" aria-hidden="true">
              <img id="ma-heroAvatar" class="member-apply-widget-hero-avatar-img" alt="" hidden />
              <svg id="ma-heroIcon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">
                <circle cx="11.5" cy="8.6" r="3.3"></circle>
                <path d="M4.8 19.1c0-2.9 3-4.8 6.7-4.8s6.7 1.9 6.7 4.8"></path>
                <path d="M17.8 4.6v3.4M16.1 6.3h3.4"></path>
              </svg>
            </span>
            <p class="member-apply-widget-hero-sub" id="memberApplySub">填写资料，申请加入成员公示</p>
            <h3 id="memberApplyTitle" class="member-apply-widget-modal-title">申请加入成员</h3>
          </div>
          <form id="memberApplyForm" class="member-apply-widget-modal-form">
            <div class="member-apply-widget-fields-card">
            <div class="member-apply-widget-form-row">
              <label class="member-apply-widget-form-label" for="ma-qqFriendLink">好友链接</label>
              <div class="member-apply-widget-qq-field">
                <div class="member-apply-widget-qq-row">
                  <input class="member-apply-widget-form-input" id="ma-qqFriendLink" name="qqFriendLink" type="text" placeholder="粘贴链接" />
                  <button type="button" class="member-apply-widget-btn-mini" id="ma-qrUploadBtn">上传二维码</button>
                </div>
                <div class="member-apply-widget-form-hint member-apply-widget-qq-hint" id="ma-qrHint" hidden></div>
                <input type="file" id="ma-qrFile" accept="image/*" style="display:none" />
              </div>
            </div>
            <div class="member-apply-widget-form-row">
              <label class="member-apply-widget-form-label" for="ma-school">学校全称 <span class="member-apply-widget-form-req">*</span></label>
              <input class="member-apply-widget-form-input" id="ma-school" name="school" type="text" required />
            </div>
            <div class="member-apply-widget-form-row">
              <label class="member-apply-widget-form-label" for="ma-displayName">账号名称 <span class="member-apply-widget-form-req">*</span></label>
              <input class="member-apply-widget-form-input" id="ma-displayName" name="displayName" type="text" required maxlength="50" />
            </div>
            <div class="member-apply-widget-form-row member-apply-widget-form-row--stacked">
              <label class="member-apply-widget-form-label" for="ma-qq">QQ账号 <span class="member-apply-widget-form-req">*</span></label>
              <input class="member-apply-widget-form-input" id="ma-qq" name="qq" type="text" inputmode="numeric" maxlength="12" placeholder="审核结果发往QQ邮箱" />
            </div>
            <div class="member-apply-widget-form-row member-apply-widget-group-row">
              <label class="member-apply-widget-form-label" for="ma-groupName">申请分组 <span class="member-apply-widget-form-req">*</span></label>
              <div class="member-apply-widget-group-control">
                <div class="member-apply-widget-form-hint" id="ma-groupHint"></div>
                <div class="member-apply-widget-select" id="ma-groupName-wrap">
                  <button type="button" class="member-apply-widget-select-trigger" id="ma-groupName-trigger" aria-haspopup="listbox" aria-expanded="false">
                    <span class="member-apply-widget-select-value is-placeholder" id="ma-groupName-label"></span>
                    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="m6 9 6 6 6-6"/></svg>
                  </button>
                  <div class="member-apply-widget-select-menu" id="ma-groupName-menu" role="listbox" hidden></div>
                </div>
              </div>
              <select class="member-apply-widget-form-input" id="ma-groupName" name="groupName" required hidden>
                <option value="">加载中...</option>
              </select>
            </div>
            <div class="member-apply-widget-form-row member-apply-widget-form-row--stacked" id="ma-captchaRow" hidden>
              <label class="member-apply-widget-form-label" for="ma-captchaCode">验证码 <span class="member-apply-widget-form-req">*</span></label>
              <div class="member-apply-widget-captcha-row">
                <input class="member-apply-widget-form-input" id="ma-captchaCode" name="captchaCode" type="text" maxlength="6" autocomplete="off" spellcheck="false" autocapitalize="off" />
                <button type="button" class="member-apply-widget-captcha-btn" id="ma-captchaRefresh" title="换一张验证码" aria-label="换一张验证码">
                  <img id="ma-captchaImage" alt="验证码" width="184" height="52" />
                </button>
              </div>
              <div class="member-apply-widget-form-hint" id="ma-captchaHint"></div>
            </div>
            </div>
            <div class="member-apply-widget-form-tip" id="ma-tip"></div>
            <div class="member-apply-widget-modal-footer">
              <button type="button" class="member-apply-widget-btn-primary" id="ma-submit">提交申请</button>
              <button type="button" class="member-apply-widget-btn-secondary">取消</button>
            </div>
          </form>
          </div>
          <div class="maw-dw-layer maw-dw-revealed" data-dw-layer="revealed" style="opacity:0;pointer-events:none" inert aria-hidden="true">
          <div class="member-apply-widget-modal-header" id="ma-verifyHeader">
            <span class="member-apply-widget-modal-icon" aria-hidden="true">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">
                <rect x="3" y="5" width="18" height="14" rx="3"></rect>
                <path d="m3.5 7 8.5 6 8.5-6"></path>
              </svg>
            </span>
            <h3 class="member-apply-widget-modal-title">验证邮箱</h3>
          </div>
          <!-- 第二步：邮箱验证码（叠放在 grid 1/1，由 WaveController 控制 opacity/inert 切换） -->
          <div class="member-apply-widget-modal-form member-apply-widget-verify" id="ma-verifyView">
            <p class="member-apply-widget-verify-sub">
              验证码已发往 <strong id="ma-verifyEmail"></strong>，5 分钟内有效。
            </p>
            <div class="member-apply-widget-code-boxes" id="ma-emailBoxes">
              <span class="member-apply-widget-code-ring" aria-hidden="true"></span>
              <input class="member-apply-widget-code-cell" id="ma-emailCode0" type="text" inputmode="numeric" maxlength="1" autocomplete="one-time-code" spellcheck="false" aria-label="验证码第 1 位" />
              <input class="member-apply-widget-code-cell" id="ma-emailCode1" type="text" inputmode="numeric" maxlength="1" autocomplete="off" spellcheck="false" aria-label="验证码第 2 位" />
              <input class="member-apply-widget-code-cell" id="ma-emailCode2" type="text" inputmode="numeric" maxlength="1" autocomplete="off" spellcheck="false" aria-label="验证码第 3 位" />
              <span class="member-apply-widget-code-dash" aria-hidden="true"></span>
              <input class="member-apply-widget-code-cell" id="ma-emailCode3" type="text" inputmode="numeric" maxlength="1" autocomplete="off" spellcheck="false" aria-label="验证码第 4 位" />
              <input class="member-apply-widget-code-cell" id="ma-emailCode4" type="text" inputmode="numeric" maxlength="1" autocomplete="off" spellcheck="false" aria-label="验证码第 5 位" />
              <input class="member-apply-widget-code-cell" id="ma-emailCode5" type="text" inputmode="numeric" maxlength="1" autocomplete="off" spellcheck="false" aria-label="验证码第 6 位" />
            </div>
            <!-- 重发要用新的一张图形码（发一次就作废），点「重新发送」时才展开 -->
            <div class="member-apply-widget-verify-captcha" id="ma-verifyCaptcha" hidden>
              <input class="member-apply-widget-form-input" id="ma-verifyCaptchaCode" type="text" maxlength="6" autocomplete="off" spellcheck="false" autocapitalize="characters" placeholder="图片里的 6 位" aria-label="重发用的图形验证码" />
              <button type="button" class="member-apply-widget-captcha-btn" id="ma-verifyCaptchaRefresh" aria-label="换一张验证码" title="换一张验证码">
                <img id="ma-verifyCaptchaImg" alt="验证码" width="184" height="52" />
              </button>
            </div>
            <div class="member-apply-widget-form-tip" id="ma-verifyTip"></div>
            <div class="member-apply-widget-verify-hint">
              填满 6 位自动提交 · 没收到？<button type="button" class="member-apply-widget-resend" id="ma-resend">重新发送</button>
            </div>
            <!-- 默认藏起来：6 位填满就自动提交，用不着按钮；万一自动提交失败
                 （网络断了、被限流），再把这排按钮露出来当兜底 -->
            <div class="member-apply-widget-modal-footer" id="ma-verifyFooter" hidden>
              <button type="button" class="member-apply-widget-btn-secondary" id="ma-back">返回修改</button>
              <button type="button" class="member-apply-widget-btn-primary" id="ma-confirm">确认提交</button>
            </div>
          </div>
          <div class="member-apply-widget-apply-success" id="ma-applySuccess" hidden>
            <div class="member-apply-widget-success-badge" aria-hidden="true">
              <svg viewBox="0 0 56 56" fill="none">
                <circle class="ma-success-circle" cx="28" cy="28" r="25" />
                <path class="ma-success-check" d="M17.5 28.5 24.5 35.5 38.5 21" />
              </svg>
            </div>
            <h3 class="member-apply-widget-modal-title member-apply-widget-success-title">申请提交成功</h3>
            <p class="member-apply-widget-success-desc" id="ma-successDesc">审核结果会发往你的邮箱，请留意查收。</p>
            <div class="member-apply-widget-success-foot">
              <span id="ma-successCountdownText">3 秒后自动关闭</span>
              <button type="button" class="member-apply-widget-success-close-btn" id="ma-successDone">立即关闭</button>
            </div>
          </div>
          </div>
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
          /* 图片是方角的，按钮圆角要把图片一起裁掉，不然暗色下四个直角戳出来 */
          overflow: hidden;
          cursor: pointer;
        }

        .member-apply-widget-captcha-btn:hover { opacity: 0.88; }

        .member-apply-widget-captcha-btn img {
          display: block;
          width: 132px;
          height: 40px;
        }

        .member-apply-widget-form-label {
          flex: 0 0 88px;
          font-size: 0.8125rem;
          font-weight: 500;
          color: var(--member-apply-widget-text-primary);
          /* 让标签文字落在输入框文字的同一水平线上：输入框上下内距 8px、
             行高继承主题的 1.7 —— 标签照抄这两条就自然对齐，
             比写死 line-height 稳（主题改了行高也不会错位）。
             不用 align-self:center：窄屏下 QQ 链接、验证码那两行会折成
             「输入框 + 按钮」上下两排，居中会让标签飘到两排中间去。 */
          line-height: 1.7;
          margin-top: 8px;
        }

        .member-apply-widget-form-row .member-apply-widget-form-input {
          flex: 1 1 auto;
          min-width: 0;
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

        .member-apply-widget-btn-mini {
          flex: 0 0 auto;
          /* 竖直方向不留内距：靠 flex 居中，让按钮和左边输入框同高
             （原来 8px 上下内距 + 行高，比输入框高出 3px，并排看着错位）。
             窄屏折成上下两排时再由 min-height 兜住，不会塌成一条 */
          display: flex;
          align-items: center;
          justify-content: center;
          min-height: 36px;
          padding: 0 14px;
          border-radius: var(--member-apply-widget-radius-sm);
          background: var(--member-apply-widget-primary);
          color: #fff;
          border: 1px solid var(--member-apply-widget-primary);
          font-size: 0.8125rem;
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
          padding: 7px 12px;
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
          margin-left: 100px;
        }

        .member-apply-widget-form-hint.is-success { color: #16a34a; }
        .member-apply-widget-form-hint.is-error { color: var(--member-apply-widget-primary); }

        /* ── 视觉对齐验证码弹窗：近黑主色 / 13 圆角 / 浅灰填充 ── */
        .member-apply-widget-modal {
          background: rgba(4, 8, 20, 0.72);
          -webkit-backdrop-filter: blur(4px);
          backdrop-filter: blur(4px);
          padding: 18px;
        }

        @keyframes member-apply-modal-mask-in {
          from { background-color: rgba(4, 8, 20, 0); }
          to { background-color: rgba(4, 8, 20, 0.72); }
        }
        @keyframes member-apply-modal-mask-out {
          from { background-color: rgba(4, 8, 20, 0.72); }
          to { background-color: rgba(4, 8, 20, 0); }
        }
        @keyframes member-apply-modal-box-in {
          from { opacity: 0; transform: scale(0.96); }
          to { opacity: 1; transform: none; }
        }
        @keyframes member-apply-modal-box-out {
          from { opacity: 1; transform: none; }
          to { opacity: 0; transform: scale(0.97); }
        }
        .member-apply-widget-modal.is-open { animation: member-apply-modal-mask-in 220ms ease-out both; }
        .member-apply-widget-modal.is-open .member-apply-widget-modal-box {
          animation: member-apply-modal-box-in 400ms cubic-bezier(0.32, 0.72, 0, 1) both;
        }
        .member-apply-widget-modal.is-closing { animation: member-apply-modal-mask-out 200ms ease-in both; }
        .member-apply-widget-modal.is-closing .member-apply-widget-modal-box {
          animation: member-apply-modal-box-out 200ms cubic-bezier(0.4, 0, 1, 1) both;
        }

        .member-apply-widget-modal-box {
          position: relative;
          max-width: 420px;
          border-radius: 22px;
          box-shadow: 0 30px 80px rgba(4, 8, 20, 0.5);
          color: #16131a;
        }

        .member-apply-widget-modal-header {
          display: flex;
          align-items: center;
          gap: 12px;
          padding: 20px 24px 0;
          border-bottom: 0;
        }
        .member-apply-widget-modal-icon {
          display: flex;
          align-items: center;
          justify-content: center;
          flex: 0 0 auto;
          width: 44px;
          height: 44px;
          border-radius: 14px;
          background: #f3f1f4;
          color: #3a3640;
        }
        .member-apply-widget-modal-icon svg { display: block; width: 21px; height: 21px; }
        .member-apply-widget-modal-title {
          flex: 1 1 auto;
          min-width: 0;
          margin: 0;
          font-family: inherit;
          font-size: 20px;
          font-weight: 700;
          line-height: 1.35;
          letter-spacing: 0;
          color: #16131a;
        }
        .member-apply-widget-modal-close {
          /* 和图标、标题同一行，靠 flex 居中；原来绝对定位在右上角，
             标题挪到图标边上后会浮在标题上方，看着像没对齐 */
          flex: 0 0 auto;
          display: flex;
          align-items: center;
          justify-content: center;
          width: 32px;
          height: 32px;
          padding: 0;
          border: 0;
          border-radius: 50%;
          background: none;
          color: #a8a2ad;
          transition: background 160ms ease, color 160ms ease;
        }
        .member-apply-widget-modal-close:hover { background: #f3f1f4; color: #16131a; }
        .member-apply-widget-modal-close:focus-visible { outline: 2px solid #16131a; outline-offset: 2px; }

        .member-apply-widget-modal-form { padding: 16px 24px 18px; gap: 12px; }

        .member-apply-widget-form-label {
          flex: 0 0 84px;
          margin-top: 13px;
          font-size: 13px;
          font-weight: 600;
          line-height: 1.5;
          color: #4a4550;
        }
        .member-apply-widget-form-req { color: #b8453c; }

        .member-apply-widget-form-input,
        .member-apply-widget-select-trigger {
          height: 46px;
          padding: 0 14px;
          border: 1.5px solid transparent;
          border-radius: 13px;
          background: #f4f2f5;
          color: #16131a;
          font-size: 15px;
          transition: background 160ms ease, border-color 160ms ease;
        }
        /* 标签与输入框保持同一行：basis 用 0，输入框的固有宽度会把整行挤到下一行 */
        .member-apply-widget-form-row .member-apply-widget-form-input,
        .member-apply-widget-form-row .member-apply-widget-select {
          flex: 1 1 0;
          min-width: 0;
        }
        .member-apply-widget-form-input::placeholder { color: #a9a3ae; }
        .member-apply-widget-form-input:hover,
        .member-apply-widget-select-trigger:hover { border-color: transparent; background: #efecef; }
        .member-apply-widget-form-input:focus,
        .member-apply-widget-select-trigger:focus-visible,
        .member-apply-widget-select-trigger.is-open {
          outline: none;
          border-color: #16131a;
          background: #fff;
          /* 主题给 input:focus-visible 挂了朱红外发光，跟这套近黑描边冲突，统一清掉 */
          box-shadow: none !important;
        }
        .member-apply-widget-select-value.is-placeholder { color: #a9a3ae; }
        .member-apply-widget-select-menu {
          padding: 5px;
          border: 1px solid #ece8ef;
          border-radius: 13px;
          box-shadow: 0 16px 36px rgba(4, 8, 20, 0.16);
        }
        .member-apply-widget-select-option { border-radius: 9px; font-size: 14px; }
        .member-apply-widget-select-option:hover { background: #f4f2f5; }
        .member-apply-widget-select-option.is-selected { background: #f4f2f5; color: #16131a; font-weight: 600; }

        .member-apply-widget-form-hint { font-size: 12px; line-height: 1.5; color: #8b8691; }
        .member-apply-widget-form-hint.is-error { color: #b8453c; }
        .member-apply-widget-form-tip { font-size: 13px; }
        .member-apply-widget-form-tip-error { color: #b8453c; }
        .member-apply-widget-form-tip-success { color: #1f7a52; }

        .member-apply-widget-btn-mini {
          min-height: 46px;
          padding: 0 14px;
          border: 0;
          border-radius: 13px;
          background: #f3f1f4;
          color: #4a4550;
          font-size: 13px;
          font-weight: 600;
          transition: background 160ms ease, transform 120ms ease;
        }
        .member-apply-widget-btn-mini:hover { background: #eae6ec; opacity: 1; }
        .member-apply-widget-btn-mini:active { transform: scale(0.97); }

        .member-apply-widget-captcha-btn {
          flex: 0 0 auto;
          border: 1.5px solid transparent;
          border-radius: 12px;
          background: #f4f2f5;
          overflow: hidden;
        }
        /* 换一张的图按高度缩放：6 位码画布 180×48，写死宽高会把字压扁 */
        .member-apply-widget-captcha-btn img { display: block; width: auto; height: 44px; }

        /* ── 六格验证码（仅邮箱验证码用）：浅灰底无边框，聚焦框单独一层跟着输入滑过去 ── */
        .member-apply-widget-code-boxes {
          display: flex;
          gap: 8px;
          align-items: center;
          position: relative;
          flex: 1 1 100%;
          min-width: 0;
          max-width: 384px;
          margin-top: 2px;
        }
        .member-apply-widget-code-ring {
          position: absolute;
          left: 0;
          top: 0;
          width: 0;
          height: 0;
          border-radius: 12px;
          border: 1.5px solid #16131a;
          background: transparent;
          opacity: 0;
          pointer-events: none;
          z-index: 2;
          box-sizing: border-box;
          will-change: transform, width, height;
          transition: transform 0.24s cubic-bezier(0.32, 0.72, 0, 1),
            width 0.24s cubic-bezier(0.32, 0.72, 0, 1),
            height 0.24s cubic-bezier(0.32, 0.72, 0, 1),
            opacity 0.14s ease;
        }
        .member-apply-widget-code-boxes.has-focus .member-apply-widget-code-ring { opacity: 1; }
        .member-apply-widget-code-cell {
          flex: 1 1 0;
          min-width: 0;
          height: 48px;
          padding: 0;
          text-align: center;
          font-family: inherit;
          font-size: 21px;
          font-weight: 600;
          line-height: 1;
          color: #1b181f;
          background: #f4f2f5;
          border: 1.5px solid transparent;
          border-radius: 12px;
          outline: none;
          caret-color: transparent;
          -webkit-appearance: none;
          appearance: none;
          transition: background 0.15s, color 0.15s;
        }
        .member-apply-widget-code-cell:focus,
        .member-apply-widget-code-cell:focus-visible {
          background: #fff !important;
          border-color: transparent !important;
          box-shadow: none !important;
          outline: 0 !important;
        }
        .member-apply-widget-code-boxes.err .member-apply-widget-code-cell { background: #fdecec; color: #7f342d; }
        .member-apply-widget-code-boxes.err .member-apply-widget-code-cell:focus { background: #fff !important; }
        .member-apply-widget-code-boxes.err .member-apply-widget-code-ring { border-color: #b8453c; }
        @keyframes member-apply-cell-pop { from { opacity: 0.25; } to { opacity: 1; } }
        .member-apply-widget-code-cell.pop { animation: member-apply-cell-pop 0.15s ease-out; }
        @keyframes member-apply-code-shake {
          0%, 100% { transform: translateX(0); }
          18% { transform: translateX(-6px); }
          36% { transform: translateX(5px); }
          54% { transform: translateX(-3px); }
          72% { transform: translateX(2px); }
        }
        .member-apply-widget-code-boxes.err { animation: member-apply-code-shake 0.34s cubic-bezier(0.36, 0.07, 0.19, 0.97); }

        /* ── 第二步：邮箱验证码视图 ── */
        .member-apply-widget-modal-form[hidden] { display: none; }
        .member-apply-widget-verify { gap: 14px; }
        .member-apply-widget-verify-sub {
          margin: 0;
          font-size: 13.5px;
          line-height: 1.6;
          color: #6f6a7a;
        }
        .member-apply-widget-verify-sub strong { color: #16131a; font-weight: 600; }
        .member-apply-widget-verify .member-apply-widget-code-boxes { max-width: none; margin-top: 0; }
        .member-apply-widget-verify .member-apply-widget-form-tip { margin: 14px 0 0; }
        .member-apply-widget-verify .member-apply-widget-form-tip:empty { margin: 0; }
        .member-apply-widget-verify-captcha { display: flex; align-items: center; gap: 8px; }
        .member-apply-widget-verify-captcha[hidden] { display: none; }
        .member-apply-widget-verify-captcha .member-apply-widget-form-input { flex: 1 1 0; min-width: 0; }
        .member-apply-widget-verify-captcha .member-apply-widget-captcha-btn { flex: 0 0 auto; overflow: hidden; }
        .member-apply-widget-verify-hint { font-size: 12.5px; color: #8b8691; }
        .member-apply-widget-resend {
          margin-left: 4px;
          padding: 0;
          border: 0;
          background: none;
          font: inherit;
          font-weight: 600;
          color: #16131a;
          cursor: pointer;
          text-decoration: underline;
          text-underline-offset: 2px;
        }
        .member-apply-widget-resend:disabled { color: #a9a3ae; text-decoration: none; cursor: default; }
        .member-apply-widget-verify.is-busy .member-apply-widget-code-cell { opacity: 0.55; pointer-events: none; }

        .member-apply-widget-modal-footer {
          display: grid;
          grid-template-columns: 1fr 1fr;
          gap: 10px;
          margin-top: 6px;
        }
        /* display:grid 会盖掉 hidden 的默认表现，兜底按钮要能真的收起来 */
        .member-apply-widget-modal-footer[hidden] { display: none; }
        .member-apply-widget-btn-primary,
        .member-apply-widget-btn-secondary {
          display: inline-flex;
          align-items: center;
          justify-content: center;
          height: 46px;
          padding: 0 16px;
          border: 0;
          border-radius: 13px;
          font-family: inherit;
          font-size: 15px;
          font-weight: 600;
          line-height: 1;
          transition: background 160ms ease, transform 120ms ease, box-shadow 160ms ease, opacity 160ms ease;
        }
        .member-apply-widget-btn-primary {
          background: #16131a;
          color: #fff;
          box-shadow: 0 2px 8px rgba(22, 19, 26, 0.16);
        }
        .member-apply-widget-btn-primary:hover { background: #2a2530; box-shadow: 0 4px 14px rgba(22, 19, 26, 0.22); }
        .member-apply-widget-btn-primary:active { transform: scale(0.97); box-shadow: 0 1px 4px rgba(22, 19, 26, 0.18); }
        .member-apply-widget-btn-primary:disabled { opacity: 0.5; cursor: default; transform: none; box-shadow: none; }
        .member-apply-widget-btn-secondary { background: #f3f1f4; color: #4a4550; }
        .member-apply-widget-btn-secondary:hover { background: #eae6ec; }
        .member-apply-widget-btn-secondary:active { transform: scale(0.97); }
        .member-apply-widget-btn-primary:focus-visible,
        .member-apply-widget-btn-secondary:focus-visible { outline: 0; box-shadow: 0 0 0 3px rgba(22, 19, 26, 0.22); }

        @media (prefers-reduced-motion: reduce) {
          .member-apply-widget-modal.is-open .member-apply-widget-modal-box,
          .member-apply-widget-modal.is-closing .member-apply-widget-modal-box { animation: none; }
          .member-apply-widget-btn-primary:active,
          .member-apply-widget-btn-secondary:active,
          .member-apply-widget-btn-mini:active { transform: none; }
        }

        @media (max-width: 640px) {
          /* iOS Safari 会把字号 <16px 的输入框自动放大，聚焦时像「放大镜」。
             手机端统一 16px，避免页面被缩放。 */
          .member-apply-widget-form-input,
          .member-apply-widget-select-trigger {
            font-size: 16px;
          }
          .member-apply-widget-modal-box {
            max-width: 100%;
          }
          .member-apply-widget-qq-row {
            flex-direction: column;
          }
          .member-apply-widget-captcha-row {
            flex-direction: column;
            align-items: stretch;
          }
        }

        /* 手机端也保持「输入框 + 按钮」同一行：basis 0 才不会按内容宽度折行 */
        .member-apply-widget-qq-row { flex-wrap: nowrap; }
        .member-apply-widget-captcha-row { flex: 1 1 0; min-width: 0; flex-wrap: nowrap; }

        @media (max-width: 640px) {
          .member-apply-widget-qq-row { flex-direction: row; }
          .member-apply-widget-captcha-row { flex-direction: row; align-items: center; }
          .member-apply-widget-btn-mini { padding: 0 12px; }
          .member-apply-widget-captcha-btn img { width: 108px; }
        }

        /* 电脑端：卡片放宽到 520；标签列贴住文字（原来 92px 却只放得下 4 个字，
           右边空出近 40px，看着像标签和输入框之间断了） */
        @media (min-width: 641px) {
          .member-apply-widget-modal { padding: 24px; }
          .member-apply-widget-modal-box { max-width: 520px; }
          .member-apply-widget-modal-header { padding: 24px 28px 0; }
          .member-apply-widget-modal-form { padding: 18px 28px 22px; gap: 14px; }
          .member-apply-widget-form-label { flex-basis: 72px; }
          .member-apply-widget-form-hint { margin-left: 84px; }
          .member-apply-widget-form-req { margin-left: 2px; }
          .member-apply-widget-captcha-btn img { width: auto; height: 44px; }
        }

        /* 手机端再收一档：行距、控件高度、标签缩进一起压紧 */
        @media (max-width: 640px) {
          .member-apply-widget-modal { padding: 14px; }
          .member-apply-widget-modal-box { border-radius: 20px; }
          .member-apply-widget-modal-header { padding: 18px 20px 0; gap: 10px; }
          .member-apply-widget-modal-icon {
            width: 40px;
            height: 40px;
            border-radius: 13px;
          }
          .member-apply-widget-modal-icon svg { width: 19px; height: 19px; }
          /* 行距 10→8；标签不再用 margin-top 顶下来，改成整行居中对齐，
             原来每行白多出 12px，六行下来卡片虚高了一截 */
          .member-apply-widget-modal-form { padding: 13px 20px 15px; gap: 8px; }
          .member-apply-widget-form-row { column-gap: 8px; align-items: center; }
          .member-apply-widget-form-input,
          .member-apply-widget-select-trigger { height: 44px; font-size: 16px; }
          /* 标签按最长的「申请分组 *」定宽，不再留一大截空白 */
          .member-apply-widget-form-label { flex-basis: 62px; margin-top: 0; }
          /* 带说明文字的行会折成两排，标签仍要贴住第一排输入框 */
          .member-apply-widget-form-row--stacked { align-items: flex-start; }
          .member-apply-widget-form-row--stacked > .member-apply-widget-form-label { margin-top: 11px; }
          .member-apply-widget-form-hint { font-size: 11.5px; line-height: 1.45; margin-left: 70px; }
          .member-apply-widget-btn-mini { min-height: 44px; }
          .member-apply-widget-modal-footer { margin-top: 4px; }
          .member-apply-widget-btn-primary,
          .member-apply-widget-btn-secondary { height: 44px; }
          /* 验证码行是「输入框 + 图片」，图片比输入框矮，标签按输入框对齐 */
          .member-apply-widget-captcha-btn img { height: 36px; }
          .member-apply-widget-code-boxes { gap: 6px; max-width: none; }
          .member-apply-widget-code-cell { height: 46px; font-size: 20px; border-radius: 11px; }
          .member-apply-widget-code-ring { border-radius: 11px; }
        }

        /* ── 暗色模式：跟随主题的 html.dark / data-theme=dark ── */
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal-box {
          background: #17161d;
          color: #eceaf2;
          border: 1px solid #2b2833;
          box-shadow: 0 30px 80px rgba(0, 0, 0, 0.62);
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal-title { color: #f2f0f7; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal-icon { background: #232129; color: #cfcadb; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal-close { color: #8f8a99; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal-close:hover { background: #232129; color: #f2f0f7; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-label { color: #cfcadb; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-req { color: #ff9d95; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-input,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-trigger { background: #232129; color: #eceaf2; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-input:hover,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-trigger:hover { background: #2a2832; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-input:focus,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-trigger:focus-visible,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-trigger.is-open {
          background: #2a2832;
          border-color: #e9e6f0;
          box-shadow: none !important;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-input::placeholder { color: #6f6a7a; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-hint { color: #9a95a4; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-hint.is-error { color: #ff9d95; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-tip-error { color: #ff9d95; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-form-tip-success { color: #6cd7a5; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-value.is-placeholder { color: #6f6a7a; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-menu {
          background: #1d1b23;
          border-color: #332f3b;
          box-shadow: 0 18px 40px rgba(0, 0, 0, 0.5);
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-option { color: #eceaf2; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-option:hover,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-option.is-selected { background: #262433; color: #fff; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-select-group-label { color: #817c8c; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-btn-mini,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-btn-secondary { background: #232129; color: #ded9e6; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-btn-mini:hover,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-btn-secondary:hover { background: #2c2934; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-btn-primary {
          background: #f0eef5;
          color: #16131a;
          box-shadow: 0 2px 10px rgba(0, 0, 0, 0.4);
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-btn-primary:hover { background: #ffffff; box-shadow: 0 6px 18px rgba(0, 0, 0, 0.45); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-captcha-btn { background: #232129; border-color: #37343f; }
        /* 图片是浅底深字，暗色下会变成卡片里唯一一块白，太扎眼；
           反相成深底浅字，和旁边的输入框连成一片，字照样看得清 */
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-captcha-btn img {
          filter: invert(1) contrast(1.05);
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-code-cell {
          background: #232129;
          color: #eceaf2;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-code-cell:focus,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-code-cell:focus-visible {
          background: #2a2832 !important;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-code-ring { border-color: #e9e6f0; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-code-boxes.err .member-apply-widget-code-cell {
          background: #3a2327;
          color: #ffb3ac;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-code-boxes.err .member-apply-widget-code-cell:focus {
          background: #2a2832 !important;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-code-boxes.err .member-apply-widget-code-ring { border-color: #ff8b82; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-verify-sub { color: #a09bab; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-verify-sub strong { color: #f2f0f7; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-verify-hint { color: #9a95a4; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-resend { color: #f0eef5; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-resend:disabled { color: #6f6a7a; }

        /* ============================================================
           0.0.76 深色高级申请卡（参考 libraries.dev/waves 卡片视觉）
           放在样式块末尾，统一用 .member-apply-widget-modal 双类选择器压过前文与 :where() 暗色规则；
           弹窗卡片无论站点明/暗主题都保持深炭灰外观，与波浪余晖同一套氛围。
           ============================================================ */
        @keyframes member-apply-modal-mask-in {
          from { background-color: rgba(14, 14, 16, 0); }
          to { background-color: rgba(14, 14, 16, 0.82); }
        }
        @keyframes member-apply-modal-mask-out {
          from { background-color: rgba(14, 14, 16, 0.82); }
          to { background-color: rgba(14, 14, 16, 0); }
        }
        @keyframes maw-wave-box-in {
          0% { opacity: 0; transform: translateY(16px) scale(0.94); }
          55% { opacity: 1; transform: translateY(-2px) scale(1.006); }
          100% { opacity: 1; transform: translateY(0) scale(1); }
        }
        /* 参考站 "leaves its colour on the edges"：波峰扫过后卡片外沿留一圈粉/青/紫彩色余晖并渐隐 */
        @keyframes maw-wave-rim-glow {
          0% { box-shadow: 0 0 0 0 rgba(255, 79, 168, 0), 0 32px 90px rgba(0, 0, 0, 0.6); }
          26% {
            box-shadow:
              -14px -10px 52px -10px rgba(255, 79, 168, 0.58),
              14px 10px 52px -10px rgba(72, 216, 238, 0.58),
              0 -16px 58px -14px rgba(154, 99, 255, 0.65),
              0 32px 90px rgba(0, 0, 0, 0.62);
          }
          62% {
            box-shadow:
              -8px -6px 38px -12px rgba(255, 79, 168, 0.24),
              8px 6px 38px -12px rgba(72, 216, 238, 0.26),
              0 -10px 40px -16px rgba(154, 99, 255, 0.3),
              0 32px 90px rgba(0, 0, 0, 0.6);
          }
          100% { box-shadow: 0 32px 90px rgba(0, 0, 0, 0.6); }
        }

        .member-apply-widget-modal {
          background: rgba(14, 14, 16, 0.82);
          -webkit-backdrop-filter: blur(6px);
          backdrop-filter: blur(6px);
          padding: 20px;
        }
        .member-apply-widget-modal.is-open .member-apply-widget-modal-box {
          animation: member-apply-modal-box-in 380ms cubic-bezier(0.32, 0.72, 0, 1) both;
        }
        .member-apply-widget-modal.is-open.is-wave-reveal .member-apply-widget-modal-box {
          animation: maw-wave-box-in 560ms cubic-bezier(0.22, 0.72, 0.24, 1) both,
                     maw-wave-rim-glow 1100ms ease-out 80ms both;
        }
        .member-apply-widget-modal.is-closing .member-apply-widget-modal-box {
          animation: member-apply-modal-box-out 200ms cubic-bezier(0.4, 0, 1, 1) both;
        }

        .member-apply-widget-modal .member-apply-widget-modal-box,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal .member-apply-widget-modal-box {
          position: relative;
          width: 100%;
          max-width: 480px;
          max-height: calc(100vh - 40px);
          max-height: calc(100dvh - 40px);
          overflow-x: visible;
          overflow-y: auto;
          background: #212123;
          color: #f4f4f6;
          border: 1px solid rgba(255, 255, 255, 0.09);
          border-radius: 32px;
          box-shadow: 0 32px 90px rgba(0, 0, 0, 0.6);
          scrollbar-width: thin;
          scrollbar-color: rgba(255, 255, 255, 0.18) transparent;
        }

        .member-apply-widget-modal .member-apply-widget-modal-close {
          position: absolute;
          top: 16px; right: 16px;
          z-index: 6;
          width: 34px; height: 34px;
          padding: 0;
          display: flex; align-items: center; justify-content: center;
          border: 0; border-radius: 50%;
          background: transparent;
          color: rgba(255, 255, 255, 0.46);
          cursor: pointer;
          transition: background 160ms ease, color 160ms ease;
        }
        .member-apply-widget-modal .member-apply-widget-modal-close:hover {
          background: rgba(255, 255, 255, 0.09);
          color: #ffffff;
        }
        .member-apply-widget-modal .member-apply-widget-modal-close:focus-visible {
          outline: 2px solid rgba(255, 255, 255, 0.6);
          outline-offset: 2px;
        }

        .member-apply-widget-modal .member-apply-widget-modal-header {
          display: flex;
          flex-direction: column;
          align-items: center;
          text-align: center;
          gap: 0;
          padding: 32px 28px 18px;
          border-bottom: 0;
        }
        .member-apply-widget-modal .member-apply-widget-modal-icon,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal .member-apply-widget-modal-icon {
          position: relative;
          display: flex; align-items: center; justify-content: center;
          flex: 0 0 auto;
          width: 58px; height: 58px;
          border-radius: 50%;
          background: #2f2f33;
          border: 1px solid rgba(255, 255, 255, 0.12);
          color: #f4f4f6;
          overflow: hidden;
          margin: 0 0 16px;
        }
        .member-apply-widget-modal .member-apply-widget-modal-icon svg {
          width: 27px; height: 27px; display: block;
        }
        .member-apply-widget-hero-avatar-img {
          width: 100%; height: 100%; object-fit: cover; display: block;
        }
        .member-apply-widget-hero-avatar-img[hidden] { display: none; }
        .member-apply-widget-modal .member-apply-widget-hero-sub {
          margin: 0 0 7px;
          font-size: 14px;
          line-height: 1.5;
          font-weight: 400;
          color: #8f9098;
          letter-spacing: 0.01em;
        }
        .member-apply-widget-modal .member-apply-widget-modal-title {
          flex: none;
          margin: 0;
          font-size: 30px;
          font-weight: 700;
          line-height: 1.2;
          letter-spacing: -0.5px;
          color: #f7f7f8;
          font-family: var(--font-sans, inherit);
        }

        .member-apply-widget-modal .member-apply-widget-modal-form {
          padding: 6px 28px 26px;
          display: flex;
          flex-direction: column;
          gap: 0;
        }
        .member-apply-widget-modal .member-apply-widget-modal-form[hidden] { display: none; }

        .member-apply-widget-modal .member-apply-widget-fields-card {
          background: #2a2a2d;
          border: 1px solid rgba(255, 255, 255, 0.07);
          border-radius: 22px;
          padding: 3px 20px;
          overflow: visible;
        }

        .member-apply-widget-modal .member-apply-widget-form-row,
        .member-apply-widget-modal .member-apply-widget-form-row--stacked {
          display: flex;
          flex-wrap: wrap;
          align-items: center;
          column-gap: 12px;
          row-gap: 4px;
          padding: 12px 0;
          margin: 0;
          border: 0;
        }
        .member-apply-widget-modal .member-apply-widget-form-row + .member-apply-widget-form-row {
          border-top: 1px solid rgba(255, 255, 255, 0.065);
        }
        .member-apply-widget-modal .member-apply-widget-form-row[hidden] { display: none; }

        .member-apply-widget-modal .member-apply-widget-form-label,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal .member-apply-widget-form-label {
          flex: 0 0 82px;
          margin: 0;
          font-size: 14px;
          font-weight: 500;
          line-height: 1.4;
          color: #94959d;
          transition: color 160ms ease;
        }
        .member-apply-widget-modal .member-apply-widget-form-row:focus-within .member-apply-widget-form-label {
          color: #f0f0f4;
        }
        .member-apply-widget-modal .member-apply-widget-form-req,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal .member-apply-widget-form-req {
          color: #d98c7a;
          margin-left: 2px;
        }

        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input {
          flex: 1 1 0;
          min-width: 0;
          width: auto;
          height: auto;
          min-height: 32px;
          padding: 4px 0;
          border: 0;
          border-radius: 0;
          background: transparent;
          color: #f7f7f9;
          font-size: 15px;
          line-height: 1.45;
          text-align: right;
          box-shadow: none !important;
        }
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input:hover,
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input:focus,
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input:focus-visible {
          background: transparent !important;
          border-color: transparent !important;
          box-shadow: none !important;
          outline: none !important;
        }
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input::placeholder {
          color: #63646c;
          opacity: 1;
        }

        .member-apply-widget-modal .member-apply-widget-form-hint,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal .member-apply-widget-form-hint {
          flex-basis: 100%;
          margin: 0 0 2px;
          font-size: 11.5px;
          line-height: 1.45;
          color: #7d7e88;
          text-align: right;
        }
        .member-apply-widget-modal .member-apply-widget-form-hint[hidden] { display: none; }
        .member-apply-widget-modal .member-apply-widget-form-hint.is-error { color: #ff8a80; }
        .member-apply-widget-modal .member-apply-widget-form-hint.is-success { color: #6fe3a5; }

        .member-apply-widget-modal .member-apply-widget-qq-field { gap: 0; }
        .member-apply-widget-modal .member-apply-widget-qq-row {
          display: flex; flex-direction: row; flex-wrap: nowrap; align-items: center;
          gap: 8px; width: 100%; min-width: 0;
        }
        .member-apply-widget-modal .member-apply-widget-btn-mini {
          flex: 0 0 auto;
          min-height: 32px; height: 32px;
          padding: 0 12px;
          border: 0; border-radius: 999px;
          background: rgba(255, 255, 255, 0.09);
          color: #e9e9ee;
          font-size: 12px; font-weight: 500;
          box-shadow: none;
        }
        .member-apply-widget-modal .member-apply-widget-btn-mini:hover { background: rgba(255, 255, 255, 0.16); opacity: 1; }

        .member-apply-widget-modal .member-apply-widget-select-trigger,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal .member-apply-widget-select-trigger {
          width: 100%; min-height: 32px; height: auto;
          padding: 4px 0;
          justify-content: flex-end;
          gap: 6px;
          border: 0; border-radius: 0;
          background: transparent;
          color: #f7f7f9;
          font-size: 15px;
          text-align: right;
          box-shadow: none !important;
        }
        .member-apply-widget-modal .member-apply-widget-select-trigger:hover,
        .member-apply-widget-modal .member-apply-widget-select-trigger:focus-visible,
        .member-apply-widget-modal .member-apply-widget-select-trigger.is-open {
          background: transparent !important;
          border-color: transparent !important;
          box-shadow: none !important;
          outline: none !important;
        }
        .member-apply-widget-modal .member-apply-widget-select-trigger svg { color: #8b8c95; flex: none; }
        .member-apply-widget-modal .member-apply-widget-select-value.is-placeholder { color: #63646c; }
        .member-apply-widget-modal .member-apply-widget-select-menu {
          left: auto; right: 0;
          min-width: 100%;
          background: #262629;
          border: 1px solid rgba(255, 255, 255, 0.1);
          border-radius: 14px;
          box-shadow: 0 18px 44px rgba(0, 0, 0, 0.55);
          padding: 5px;
          z-index: 30;
        }
        .member-apply-widget-modal .member-apply-widget-select-option { color: #ececf0; font-size: 14px; padding: 9px 12px; }
        .member-apply-widget-modal .member-apply-widget-select-option:hover { background: rgba(255, 255, 255, 0.07); }
        .member-apply-widget-modal .member-apply-widget-select-option.is-selected { background: rgba(255, 255, 255, 0.12); color: #ffffff; font-weight: 600; }
        .member-apply-widget-modal .member-apply-widget-select-group-label { color: #8b8c95; }

        .member-apply-widget-modal .member-apply-widget-captcha-row { justify-content: flex-end; }
        .member-apply-widget-modal .member-apply-widget-captcha-btn {
          background: rgba(255, 255, 255, 0.06);
          border: 1px solid rgba(255, 255, 255, 0.08);
          border-radius: 10px;
        }
        .member-apply-widget-modal .member-apply-widget-captcha-btn img { filter: invert(1) contrast(1.08); }

        .member-apply-widget-modal .member-apply-widget-form-tip {
          margin: 10px 0 0; min-height: 0;
          text-align: center; font-size: 13px; line-height: 1.5;
        }
        .member-apply-widget-modal .member-apply-widget-form-tip:empty { margin-top: 0; }
        .member-apply-widget-modal .member-apply-widget-form-tip-error { color: #ff8a80; }
        .member-apply-widget-modal .member-apply-widget-form-tip-success { color: #6fe3a5; }

        .member-apply-widget-modal .member-apply-widget-modal-footer {
          display: flex;
          flex-direction: column;
          gap: 4px;
          margin-top: 20px;
        }
        .member-apply-widget-modal .member-apply-widget-modal-footer[hidden] { display: none; }
        .member-apply-widget-modal .member-apply-widget-btn-primary {
          width: 100%;
          height: 54px;
          padding: 0 20px;
          border: 0;
          border-radius: 999px;
          background: #f4f4f6;
          color: #161618;
          font-size: 16px;
          font-weight: 600;
          letter-spacing: 0.01em;
          box-shadow: none;
          cursor: pointer;
        }
        .member-apply-widget-modal .member-apply-widget-btn-primary:hover {
          background: #ffffff;
          color: #101012;
          transform: translateY(-1px);
          box-shadow: 0 10px 26px -10px rgba(255, 255, 255, 0.32);
        }
        .member-apply-widget-modal .member-apply-widget-btn-primary:active { transform: scale(0.985); box-shadow: none; }
        .member-apply-widget-modal .member-apply-widget-btn-primary:disabled { opacity: 0.55; cursor: not-allowed; transform: none; box-shadow: none; }
        .member-apply-widget-modal .member-apply-widget-btn-primary:focus-visible { outline: 0; box-shadow: 0 0 0 3px rgba(255, 255, 255, 0.26) !important; }
        .member-apply-widget-modal .member-apply-widget-btn-secondary {
          width: 100%;
          height: 34px;
          border: 0;
          border-radius: 10px;
          background: transparent;
          color: #8a8b94;
          font-size: 13.5px;
          font-weight: 500;
          box-shadow: none;
        }
        .member-apply-widget-modal .member-apply-widget-btn-secondary:hover {
          background: transparent;
          color: #dcdee4;
        }
        .member-apply-widget-modal .member-apply-widget-btn-secondary:focus-visible { outline: 2px solid rgba(255,255,255,0.4); box-shadow: none; }
        /* 0.0.77 精修：对齐参考卡底部单按钮，好友链接与图形码行留白 */
        .member-apply-widget-modal #memberApplyForm .member-apply-widget-modal-footer .member-apply-widget-btn-secondary { display: none; }
        .member-apply-widget-modal .member-apply-widget-modal-footer { margin-top: 18px; }
        .member-apply-widget-modal .member-apply-widget-qq-field { flex: 1 1 0; min-width: 0; }
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row { gap: 8px; }
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input {
          flex: 0 1 88px;
          width: 88px;
          min-height: 36px;
          padding: 6px 10px;
          border-radius: 10px;
          background: rgba(255, 255, 255, 0.065) !important;
          text-align: center;
          letter-spacing: 0.12em;
          font-weight: 600;
        }
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input:focus,
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input:focus-visible {
          background: rgba(255, 255, 255, 0.11) !important;
        }
        .member-apply-widget-modal .member-apply-widget-captcha-btn { padding: 0; background: rgba(255, 255, 255, 0.06); overflow: hidden; height: 36px; }
        .member-apply-widget-modal .member-apply-widget-captcha-btn img { height: 34px !important; width: auto !important; border-radius: 8px; }

        /* 第二步：邮箱验证码深色适配 */
        .member-apply-widget-modal .member-apply-widget-verify {
          padding: 6px 28px 26px;
          gap: 16px;
        }
        .member-apply-widget-modal .member-apply-widget-verify-sub { text-align: center; font-size: 14px; color: #9a9ba4; margin: 0; }
        .member-apply-widget-modal .member-apply-widget-verify-sub strong { color: #f7f7f9; }
        .member-apply-widget-modal .member-apply-widget-code-cell,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal .member-apply-widget-code-cell {
          height: 56px;
          background: #2a2a2d !important;
          color: #ffffff !important;
          border: 1px solid rgba(255, 255, 255, 0.08);
          border-radius: 14px;
          font-size: 23px;
          box-shadow: none !important;
        }
        .member-apply-widget-modal .member-apply-widget-code-cell:focus,
        .member-apply-widget-modal .member-apply-widget-code-cell:focus-visible {
          background: #2f2f34 !important;
          border-color: transparent !important;
          box-shadow: none !important;
        }
        .member-apply-widget-modal .member-apply-widget-code-ring { border: 2px solid #f4f4f6; border-radius: 14px; }
        .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-cell {
          background: rgba(255, 107, 107, 0.14) !important;
          color: #ffb4ab !important;
        }
        .member-apply-widget-modal .member-apply-widget-verify-captcha .member-apply-widget-form-input {
          background: #2a2a2d;
          border: 1px solid rgba(255, 255, 255, 0.08);
          border-radius: 12px;
          height: 46px;
          padding: 0 14px;
          text-align: left;
          color: #f7f7f9;
          font-size: 16px;
        }
        .member-apply-widget-modal .member-apply-widget-verify-captcha .member-apply-widget-form-input::placeholder { color: #63646c; }
        .member-apply-widget-modal .member-apply-widget-verify-hint { text-align: center; font-size: 12.5px; color: #8a8b94; }
        .member-apply-widget-modal .member-apply-widget-resend { color: #f4f4f6; text-decoration: none; font-weight: 600; }
        .member-apply-widget-modal .member-apply-widget-resend:hover { text-decoration: underline; }
        .member-apply-widget-modal .member-apply-widget-resend:disabled { color: #6a6b74; text-decoration: none; }

        @media (max-width: 640px) {
          .member-apply-widget-modal { padding: 12px; }
          .member-apply-widget-modal .member-apply-widget-modal-box,
          :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"]) .member-apply-widget-modal .member-apply-widget-modal-box {
            max-width: 100%;
            border-radius: 26px;
            max-height: calc(100dvh - 24px);
          }
          .member-apply-widget-modal .member-apply-widget-modal-header { padding: 24px 20px 14px; }
          .member-apply-widget-modal .member-apply-widget-modal-icon { width: 52px; height: 52px; margin-bottom: 13px; }
          .member-apply-widget-modal .member-apply-widget-modal-title { font-size: 25px; }
          .member-apply-widget-modal .member-apply-widget-hero-sub { font-size: 13px; }
          .member-apply-widget-modal .member-apply-widget-modal-form,
          .member-apply-widget-modal .member-apply-widget-verify { padding: 4px 18px 20px; }
          .member-apply-widget-modal .member-apply-widget-fields-card { padding: 2px 16px; border-radius: 18px; }
          .member-apply-widget-modal .member-apply-widget-form-row { padding: 10px 0; column-gap: 10px; }
          .member-apply-widget-modal .member-apply-widget-form-label { flex-basis: 74px; font-size: 13.5px; }
          .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input,
          .member-apply-widget-modal .member-apply-widget-select-trigger { font-size: 16px; min-height: 34px; }
          .member-apply-widget-modal .member-apply-widget-btn-primary { height: 50px; font-size: 15.5px; }
          .member-apply-widget-modal .member-apply-widget-code-cell { height: 48px; font-size: 20px; }
        }

        /* 0.0.78 明暗自适应：浅色白卡配深色胶囊，深色深灰卡配白色胶囊 */
        @keyframes maw-mask-light-in {
          from { background-color: rgba(18, 20, 26, 0); }
          to { background-color: rgba(18, 20, 26, 0.42); }
        }
        @keyframes maw-mask-light-out {
          from { background-color: rgba(18, 20, 26, 0.42); }
          to { background-color: rgba(18, 20, 26, 0); }
        }
        @keyframes maw-wave-rim-glow-light {
          0% { box-shadow: 0 0 0 0 rgba(255, 79, 168, 0), 0 28px 80px rgba(15, 18, 30, 0.2); }
          26% {
            box-shadow:
              -14px -10px 52px -10px rgba(255, 79, 168, 0.5),
              14px 10px 52px -10px rgba(72, 216, 238, 0.52),
              0 -16px 58px -14px rgba(154, 99, 255, 0.56),
              0 28px 80px rgba(15, 18, 30, 0.2);
          }
          62% {
            box-shadow:
              -8px -6px 38px -12px rgba(255, 79, 168, 0.2),
              8px 6px 38px -12px rgba(72, 216, 238, 0.22),
              0 -10px 40px -16px rgba(154, 99, 255, 0.25),
              0 28px 80px rgba(15, 18, 30, 0.2);
          }
          100% { box-shadow: 0 28px 80px rgba(15, 18, 30, 0.2); }
        }

        /* —— 浅色默认 —— */
        .member-apply-widget-modal { background: rgba(18, 20, 26, 0.42); }
        .member-apply-widget-modal.is-open { animation: maw-mask-light-in 200ms ease-out both; }
        .member-apply-widget-modal.is-closing { animation: maw-mask-light-out 160ms ease-in both; }
        .member-apply-widget-modal.is-open.is-wave-reveal .member-apply-widget-modal-box {
          animation: maw-wave-box-in 560ms cubic-bezier(0.22, 0.72, 0.24, 1) both,
                     maw-wave-rim-glow-light 1100ms ease-out 80ms both;
        }
        .member-apply-widget-modal .member-apply-widget-modal-box {
          background: #ffffff; color: #17171a;
          border: 1px solid rgba(17, 17, 26, 0.08);
          box-shadow: 0 28px 80px rgba(15, 18, 30, 0.2);
          scrollbar-color: rgba(0, 0, 0, 0.18) transparent;
        }
        .member-apply-widget-modal .member-apply-widget-modal-close { color: rgba(23, 23, 26, 0.42); }
        .member-apply-widget-modal .member-apply-widget-modal-close:hover { background: rgba(17, 17, 26, 0.06); color: #17171a; }
        .member-apply-widget-modal .member-apply-widget-modal-icon { background: #f2f2f5; border-color: rgba(17, 17, 26, 0.06); color: #3a3a44; }
        .member-apply-widget-modal .member-apply-widget-hero-sub { color: #8a8b95; }
        .member-apply-widget-modal .member-apply-widget-modal-title { color: #17171a; }

        .member-apply-widget-modal .member-apply-widget-fields-card { background: #f4f4f6; border-color: rgba(17, 17, 26, 0.045); }
        .member-apply-widget-modal .member-apply-widget-form-row + .member-apply-widget-form-row { border-top-color: rgba(17, 17, 26, 0.06); }
        .member-apply-widget-modal .member-apply-widget-form-label { color: #82838d; }
        .member-apply-widget-modal .member-apply-widget-form-row:focus-within .member-apply-widget-form-label { color: #17171a; }
        .member-apply-widget-modal .member-apply-widget-form-req { color: #d96b5f; }
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input { color: #17171a; }
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input::placeholder { color: #9899a3; }
        .member-apply-widget-modal .member-apply-widget-form-hint { color: #8a8b95; }
        .member-apply-widget-modal .member-apply-widget-form-hint:empty { display: none; }
        .member-apply-widget-modal .member-apply-widget-form-hint.is-error { color: #d94343; }
        .member-apply-widget-modal .member-apply-widget-form-hint.is-success { color: #1f9d5c; }

        .member-apply-widget-modal .member-apply-widget-btn-mini {
          background: #ffffff; color: #2b2b32;
          border: 1px solid rgba(17, 17, 26, 0.08);
          box-shadow: 0 1px 2px rgba(0, 0, 0, 0.03);
        }
        .member-apply-widget-modal .member-apply-widget-btn-mini:hover { background: #f1f1f5; }
        .member-apply-widget-modal .member-apply-widget-select-trigger { color: #17171a; }
        .member-apply-widget-modal .member-apply-widget-select-trigger svg { color: #8a8b95; }
        .member-apply-widget-modal .member-apply-widget-select-value.is-placeholder { color: #aaabb4; }
        .member-apply-widget-modal .member-apply-widget-select-menu {
          background: #ffffff; border-color: rgba(17, 17, 26, 0.09);
          box-shadow: 0 16px 40px rgba(15, 18, 30, 0.14);
        }
        .member-apply-widget-modal .member-apply-widget-select-option { color: #232329; }
        .member-apply-widget-modal .member-apply-widget-select-option:hover { background: rgba(17, 17, 26, 0.045); }
        .member-apply-widget-modal .member-apply-widget-select-option.is-selected { background: rgba(17, 17, 26, 0.08); color: #111115; }
        .member-apply-widget-modal .member-apply-widget-select-group-label { color: #8a8b95; }

        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input {
          background: #ffffff !important; color: #17171a;
          box-shadow: inset 0 0 0 1px rgba(17, 17, 26, 0.09) !important;
        }
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input:focus,
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input:focus-visible {
          background: #ffffff !important;
          box-shadow: inset 0 0 0 1.5px rgba(23, 23, 26, 0.36) !important;
        }
        .member-apply-widget-modal .member-apply-widget-captcha-btn { background: #ffffff; border-color: rgba(17, 17, 26, 0.08); }
        .member-apply-widget-modal .member-apply-widget-captcha-btn img { filter: none !important; }

        .member-apply-widget-modal .member-apply-widget-btn-primary { background: #17171a; color: #ffffff; }
        .member-apply-widget-modal .member-apply-widget-btn-primary:hover {
          background: #000000; color: #ffffff; transform: translateY(-1px);
          box-shadow: 0 10px 24px -10px rgba(0, 0, 0, 0.4);
        }
        .member-apply-widget-modal .member-apply-widget-btn-primary:focus-visible { box-shadow: 0 0 0 3px rgba(23, 23, 26, 0.2) !important; }

        .member-apply-widget-modal .member-apply-widget-verify-sub { color: #8a8b95; }
        .member-apply-widget-modal .member-apply-widget-verify-sub strong { color: #17171a; }
        .member-apply-widget-modal .member-apply-widget-code-cell {
          background: #f4f4f6 !important; color: #17171a !important;
          border-color: rgba(17, 17, 26, 0.07);
        }
        .member-apply-widget-modal .member-apply-widget-code-cell:focus,
        .member-apply-widget-modal .member-apply-widget-code-cell:focus-visible {
          background: #ffffff !important;
          border-color: rgba(23, 23, 26, 0.35) !important;
        }
        .member-apply-widget-modal .member-apply-widget-code-ring { border-color: #17171a; }
        .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-cell {
          background: rgba(217, 67, 67, 0.08) !important; color: #d94343 !important;
        }
        .member-apply-widget-modal .member-apply-widget-verify-captcha .member-apply-widget-form-input {
          background: #f4f4f6; border-color: rgba(17, 17, 26, 0.07); color: #17171a;
        }
        .member-apply-widget-modal .member-apply-widget-verify-captcha .member-apply-widget-form-input::placeholder { color: #aaabb4; }
        .member-apply-widget-modal .member-apply-widget-verify-hint { color: #8a8b95; }
        .member-apply-widget-modal .member-apply-widget-resend { color: #17171a; }
        .member-apply-widget-modal .member-apply-widget-resend:disabled { color: #a5a6af; }
        .member-apply-widget-modal #ma-verifyFooter { flex-direction: row; align-items: center; gap: 12px; }
        .member-apply-widget-modal #ma-verifyFooter .member-apply-widget-btn-secondary {
          flex: 0 0 auto; width: auto; height: 50px; padding: 0 22px;
          border-radius: 999px; background: #f0f0f3; color: #3a3a44; font-size: 14.5px;
        }
        .member-apply-widget-modal #ma-verifyFooter .member-apply-widget-btn-secondary:hover { background: #e7e7ec; color: #17171a; }
        .member-apply-widget-modal #ma-verifyFooter .member-apply-widget-btn-primary { flex: 1 1 0; height: 50px; font-size: 15.5px; }

        /* —— 深色模式覆盖 —— */
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal { background: rgba(14, 14, 16, 0.82); animation: member-apply-modal-mask-in 220ms ease-out both; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal.is-closing { animation: member-apply-modal-mask-out 200ms ease-in both; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal.is-open.is-wave-reveal .member-apply-widget-modal-box {
          animation: maw-wave-box-in 560ms cubic-bezier(0.22, 0.72, 0.24, 1) both,
                     maw-wave-rim-glow 1100ms ease-out 80ms both;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-modal-box {
          background: #212123; color: #f4f4f6;
          border-color: rgba(255, 255, 255, 0.09);
          box-shadow: 0 32px 90px rgba(0, 0, 0, 0.6);
          scrollbar-color: rgba(255, 255, 255, 0.18) transparent;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-modal-close { color: rgba(255, 255, 255, 0.46); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-modal-close:hover { background: rgba(255, 255, 255, 0.09); color: #ffffff; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-modal-icon { background: #2f2f33; border-color: rgba(255, 255, 255, 0.12); color: #f4f4f6; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-hero-sub { color: #8f9098; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-modal-title { color: #f7f7f8; }

        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-fields-card { background: #2a2a2d; border-color: rgba(255, 255, 255, 0.07); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-row + .member-apply-widget-form-row { border-top-color: rgba(255, 255, 255, 0.065); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-label { color: #94959d; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-row:focus-within .member-apply-widget-form-label { color: #f0f0f4; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-req { color: #d98c7a; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input { color: #f7f7f9; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input::placeholder { color: #63646c; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-hint { color: #7d7e88; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-hint.is-error { color: #ff8a80; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-hint.is-success { color: #6fe3a5; }

        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-btn-mini { background: rgba(255, 255, 255, 0.09); color: #e9e9ee; border-color: transparent; box-shadow: none; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-btn-mini:hover { background: rgba(255, 255, 255, 0.16); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-select-trigger { color: #f7f7f9; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-select-trigger svg { color: #8b8c95; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-select-value.is-placeholder { color: #63646c; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-select-menu { background: #262629; border-color: rgba(255, 255, 255, 0.1); box-shadow: 0 18px 44px rgba(0, 0, 0, 0.55); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-select-option { color: #ececf0; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-select-option:hover { background: rgba(255, 255, 255, 0.07); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-select-option.is-selected { background: rgba(255, 255, 255, 0.12); color: #ffffff; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-select-group-label { color: #8b8c95; }

        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input {
          background: rgba(255, 255, 255, 0.065) !important; color: #f7f7f9;
          box-shadow: none !important;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input:focus,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input:focus-visible {
          background: rgba(255, 255, 255, 0.11) !important;
          box-shadow: none !important;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-captcha-btn { background: rgba(255, 255, 255, 0.06); border-color: rgba(255, 255, 255, 0.08); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-captcha-btn img { filter: invert(1) contrast(1.08) !important; }

        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-btn-primary { background: #f4f4f6; color: #161618; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-btn-primary:hover {
          background: #ffffff; color: #101012;
          box-shadow: 0 10px 26px -10px rgba(255, 255, 255, 0.32);
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-btn-primary:focus-visible { box-shadow: 0 0 0 3px rgba(255, 255, 255, 0.26) !important; }

        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-verify-sub { color: #9a9ba4; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-verify-sub strong { color: #f7f7f9; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-cell { background: #2a2a2d !important; color: #ffffff !important; border-color: rgba(255, 255, 255, 0.08); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-cell:focus,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-cell:focus-visible { background: #2f2f34 !important; border-color: transparent !important; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-ring { border-color: #f4f4f6; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-cell { background: rgba(255, 107, 107, 0.14) !important; color: #ffb4ab !important; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-verify-captcha .member-apply-widget-form-input { background: #2a2a2d; border-color: rgba(255, 255, 255, 0.08); color: #f7f7f9; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-verify-captcha .member-apply-widget-form-input::placeholder { color: #63646c; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-verify-hint { color: #8a8b94; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-resend { color: #f4f4f6; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-resend:disabled { color: #6a6b74; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal #ma-verifyFooter .member-apply-widget-btn-secondary { background: #2f2f34; color: #e8e8ee; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal #ma-verifyFooter .member-apply-widget-btn-secondary:hover { background: #38383e; color: #ffffff; }


        /* 0.0.81 链接输入收纳上传按钮 / 验证码输入框同上行 / 提示字重精修 */
        .member-apply-widget-modal .member-apply-widget-qq-row { gap: 0; }
        .member-apply-widget-modal .member-apply-widget-btn-mini {
          max-width: 120px; opacity: 1; margin-left: 8px;
          overflow: hidden; white-space: nowrap;
          transition: max-width 280ms cubic-bezier(0.32, 0.72, 0, 1),
                      opacity 180ms ease,
                      padding 280ms cubic-bezier(0.32, 0.72, 0, 1),
                      margin-left 280ms cubic-bezier(0.32, 0.72, 0, 1),
                      border-color 180ms ease;
        }
        .member-apply-widget-modal .member-apply-widget-qq-row.is-link-filled .member-apply-widget-btn-mini {
          max-width: 0; opacity: 0;
          padding-left: 0; padding-right: 0; margin-left: 0;
          border-width: 0; pointer-events: none;
        }

        /* 验证码输入框直接沿用上面普通输入框（透明右对齐） */
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input,
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input:focus,
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input:focus-visible {
          flex: 1 1 0; width: auto; min-height: 32px;
          padding: 4px 0; border: 0; border-radius: 0;
          background: transparent !important;
          box-shadow: none !important;
          text-align: right; letter-spacing: 0.06em;
          font-weight: 400;
        }
        @media (max-width: 640px) {
          .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-captcha-row .member-apply-widget-form-input { font-size: 16px; }
        }

        /* 提示文字体统一：placeholder 13.5px 轻灰，hint 12.5px 低饱和 */
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input::placeholder {
          font-size: 13.5px; font-weight: 400; letter-spacing: 0;
        }
        .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input::placeholder { color: #a0a2ac; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-fields-card .member-apply-widget-form-input::placeholder { color: #787a85; }
        .member-apply-widget-modal .member-apply-widget-hero-sub { font-size: 13.5px; letter-spacing: 0.02em; }
        .member-apply-widget-modal .member-apply-widget-hero-sub:empty { display: none; }
        .member-apply-widget-modal .member-apply-widget-hero-sub { color: #9596a0; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-hero-sub { color: #93949e; }
        .member-apply-widget-modal .member-apply-widget-form-hint { font-size: 12.5px; line-height: 1.5; font-weight: 400; color: #8b8d97; }
        .member-apply-widget-modal .member-apply-widget-form-hint.is-success { color: #3f7d5c; }
        .member-apply-widget-modal .member-apply-widget-form-hint.is-error { color: #c94a4a; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-hint { color: #82848f; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-hint.is-success { color: #7cc7a0; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-form-hint.is-error { color: #f08a85; }


        /* 0.0.83 QQ / 账号名称行自动收纳与名片式标题副标题联动 */
        .member-apply-widget-modal .member-apply-widget-fields-card > .member-apply-widget-form-row:has(> #ma-qq),
        .member-apply-widget-modal .member-apply-widget-fields-card > .member-apply-widget-form-row:has(> #ma-displayName) {
          max-height: 140px;
          overflow: hidden;
          transition: max-height 340ms cubic-bezier(0.32, 0.72, 0, 1),
                      padding-top 340ms cubic-bezier(0.32, 0.72, 0, 1),
                      padding-bottom 340ms cubic-bezier(0.32, 0.72, 0, 1),
                      opacity 220ms ease,
                      border-top-color 220ms ease;
        }
        .member-apply-widget-modal .member-apply-widget-fields-card > .member-apply-widget-form-row.is-collapsed-row {
          max-height: 0 !important;
          padding-top: 0 !important;
          padding-bottom: 0 !important;
          opacity: 0 !important;
          border-top-color: transparent !important;
          pointer-events: none;
        }
        .member-apply-widget-modal .member-apply-widget-modal-title.is-name-editable {
          cursor: pointer;
          transition: color 160ms ease;
        }
        .member-apply-widget-modal .member-apply-widget-modal-title.is-name-editable:hover {
          color: #c94b50;
        }
:where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-modal-title.is-name-editable:hover { color: #ff9aa0; }


        /* 0.0.85 紧凑名片头部间距 + 卡片内波浪视图过渡 */
        .member-apply-widget-modal .member-apply-widget-modal-header {
          gap: 0 !important;
          padding: 30px 28px 16px !important;
        }
        .member-apply-widget-modal .member-apply-widget-modal-icon {
          margin: 0 0 8px !important;
        }
        .member-apply-widget-modal .member-apply-widget-hero-sub {
          margin: 0 0 4px !important;
          line-height: 1.35 !important;
        }
        .member-apply-widget-modal .member-apply-widget-modal-title {
          margin: 0 !important;
          line-height: 1.22 !important;
        }
        @media (max-width: 640px) {
          .member-apply-widget-modal .member-apply-widget-modal-header { padding: 24px 20px 12px !important; }
          .member-apply-widget-modal .member-apply-widget-modal-icon { margin-bottom: 7px !important; }
        }

        .member-apply-widget-modal .member-apply-widget-modal-form,
        .member-apply-widget-modal .member-apply-widget-verify {
          transition: transform 520ms cubic-bezier(0.22, 0.72, 0.24, 1),
                      filter 520ms ease, opacity 520ms ease;
        }
        .member-apply-widget-modal .member-apply-widget-maw-depart {
          transform: translateY(-18px) scale(0.985) !important;
          filter: blur(3px) !important;
          opacity: 0.35 !important;
        }
        .member-apply-widget-modal .member-apply-widget-maw-arrive {
          transform: translateY(22px) !important;
          filter: blur(4px) !important;
          transition: none !important;
        }


        /* 0.0.88 原版 DistortionWave 双层舞台（对齐 npm distortion-waves 的 React DOM 契约） */
        .member-apply-widget-modal .maw-dw-stage {
          display: grid;
          isolation: isolate;
          position: relative;
          width: 100%;
          min-width: 0;
        }
        .member-apply-widget-modal .maw-dw-layer {
          grid-area: 1 / 1;
          min-width: 0;
          min-height: 0;
          isolation: isolate;
          background: #ffffff;
          border-radius: 30px;
        }
        .member-apply-widget-modal .member-apply-widget-modal-close {
          z-index: 40 !important;
        }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .maw-dw-layer {
          background: #212123;
        }


        /* 0.0.90 波浪结束后验证卡高度贴合内容 + 6 格码底色微调 */
        .member-apply-widget-modal .maw-dw-stage { transition: height 360ms cubic-bezier(0.22, 0.72, 0, 1); }
        .member-apply-widget-modal .maw-dw-stage.is-settled-verify .maw-dw-layer { align-self: start; }
        .member-apply-widget-modal .maw-dw-stage.is-settled-verify { overflow: hidden; }
        .member-apply-widget-modal .maw-dw-stage.is-settled-verify .maw-dw-content { overflow: hidden; }
        .member-apply-widget-modal .member-apply-widget-code-cell { background: #efeff2 !important; border-color: rgba(17, 17, 26, 0.08); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-cell { background: #2a2a2d !important; border-color: rgba(255, 255, 255, 0.08); }

        /* 0.0.93 分组提示与下拉同行 + 晚安计划同款 3-3 验证码格 + 提交成功反馈 + 高度柔和收拢 */
        .member-apply-widget-modal .maw-dw-stage { transition: height 680ms cubic-bezier(0.32, 0.72, 0, 1); }

        .member-apply-widget-modal .member-apply-widget-group-row { flex-wrap: nowrap !important; align-items: center !important; }
        .member-apply-widget-modal .member-apply-widget-group-control {
          flex: 1 1 0; min-width: 0; display: flex; align-items: center; justify-content: flex-end; gap: 10px;
        }
        .member-apply-widget-modal .member-apply-widget-group-control #ma-groupHint {
          flex: 0 0 auto; margin: 0; font-size: 12.5px; line-height: 1.3; white-space: nowrap; text-align: right;
        }
        .member-apply-widget-modal .member-apply-widget-group-control #ma-groupHint:empty { display: none; }
        .member-apply-widget-modal .member-apply-widget-group-control .member-apply-widget-select {
          flex: 0 1 auto; min-width: 108px; max-width: 64%; width: auto;
        }
        .member-apply-widget-modal .member-apply-widget-group-control .member-apply-widget-select-value {
          min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
        }

        .member-apply-widget-modal .member-apply-widget-code-boxes { gap: 8px; align-items: center; position: relative; }
        .member-apply-widget-modal .member-apply-widget-code-dash {
          flex: 0 0 auto; width: 10px; height: 2px; border-radius: 1px; background: #c8c3cd;
          font-size: 0; line-height: 0; overflow: hidden; color: transparent;
        }
        .member-apply-widget-modal .member-apply-widget-code-cell {
          flex: 1 1 0; min-width: 0; height: 46px !important; padding: 0;
          font-family: 'Helvetica Neue', Arial, sans-serif; font-size: 24px !important; font-weight: 500 !important; line-height: 1;
          color: #1b181f !important; background: #f4f2f5 !important; border: 1.5px solid transparent !important;
          border-radius: 11px !important; caret-color: transparent; box-shadow: none !important;
        }
        .member-apply-widget-modal .member-apply-widget-code-cell:focus,
        .member-apply-widget-modal .member-apply-widget-code-cell:focus-visible {
          background: #ffffff !important; border-color: transparent !important; box-shadow: none !important; outline: 0 !important;
        }
        .member-apply-widget-modal .member-apply-widget-code-ring { border: 1.5px solid #16131a !important; border-radius: 13px; }
        .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-cell {
          background: #fdecec !important; color: #7f342d !important; border-color: transparent !important;
        }
        .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-cell:focus,
        .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-cell:focus-visible {
          background: #ffffff !important;
        }
        .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-ring { border-color: #b8453c !important; }
        .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-dash { background: #e3b3ae; }
        .member-apply-widget-modal .member-apply-widget-verify.is-busy .member-apply-widget-code-boxes { opacity: 0.55; pointer-events: none; }
        .member-apply-widget-modal .member-apply-widget-verify-busy-tip { color: #6f7080 !important; font-size: 13px !important; }

        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-cell { background: #232129 !important; color: #f2f0f7 !important; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-cell:focus,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-cell:focus-visible { background: #2a2832 !important; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-ring { border-color: #e9e6f0 !important; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-dash { background: #4a4655; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-cell { background: #3a2327 !important; color: #ffb3ac !important; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-cell:focus,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-cell:focus-visible { background: #2a2832 !important; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-ring { border-color: #ff8b82 !important; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-code-boxes.err .member-apply-widget-code-dash { background: #6a4550; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-verify-busy-tip { color: #a09bab !important; }

        .member-apply-widget-modal .member-apply-widget-apply-success {
          display: flex; flex-direction: column; align-items: center; justify-content: center; text-align: center;
          padding: 34px 28px 30px; box-sizing: border-box;
        }
        .member-apply-widget-modal .member-apply-widget-apply-success[hidden] { display: none !important; }
        .member-apply-widget-modal .member-apply-widget-success-badge {
          width: 72px; height: 72px; border-radius: 50%; background: rgba(31, 157, 92, 0.1);
          display: flex; align-items: center; justify-content: center; margin-bottom: 16px;
        }
        .member-apply-widget-modal .member-apply-widget-success-badge svg { width: 46px; height: 46px; display: block; }
        .member-apply-widget-modal .ma-success-circle {
          fill: none; stroke: #1f9d5c; stroke-width: 2.5; stroke-dasharray: 160; stroke-dashoffset: 160;
          animation: maDrawCircle 0.5s cubic-bezier(0.32, 0.72, 0, 1) forwards;
        }
        .member-apply-widget-modal .ma-success-check {
          fill: none; stroke: #1f9d5c; stroke-width: 3.4; stroke-linecap: round; stroke-linejoin: round;
          stroke-dasharray: 40; stroke-dashoffset: 40;
          animation: maDrawCheck 0.32s cubic-bezier(0.32, 0.72, 0, 1) 0.34s forwards;
        }
        .member-apply-widget-apply-success.is-entering .member-apply-widget-success-badge { animation: maSuccessPop 0.48s cubic-bezier(0.32, 0.72, 0, 1) both; }
        @keyframes maDrawCircle { to { stroke-dashoffset: 0; } }
        @keyframes maDrawCheck { to { stroke-dashoffset: 0; } }
        @keyframes maSuccessPop { 0% { transform: scale(0.82); opacity: 0.4; } 100% { transform: scale(1); opacity: 1; } }
        .member-apply-widget-modal .member-apply-widget-success-title { margin: 0 0 8px; }
        .member-apply-widget-modal .member-apply-widget-success-desc { margin: 0; font-size: 13.5px; line-height: 1.65; color: #7a7b86; word-break: break-word; max-width: 330px; }
        .member-apply-widget-modal .member-apply-widget-success-foot {
          margin-top: 22px; display: flex; flex-direction: column; align-items: center; gap: 11px;
          font-size: 12px; color: #a0a1aa;
        }
        .member-apply-widget-modal .member-apply-widget-success-close-btn {
          height: 44px; padding: 0 32px; border: 0; border-radius: 999px; cursor: pointer;
          background: #17171a; color: #ffffff; font-size: 14.5px; font-weight: 500; font-family: inherit;
          box-shadow: 0 6px 16px -8px rgba(0, 0, 0, 0.35); transition: transform 120ms ease, background 160ms ease;
        }
        .member-apply-widget-modal .member-apply-widget-success-close-btn:hover { background: #2a2a30; }
        .member-apply-widget-modal .member-apply-widget-success-close-btn:active { transform: scale(0.97); }

        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-success-badge { background: rgba(111, 227, 165, 0.14); }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .ma-success-circle,
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .ma-success-check { stroke: #6fe3a5; }
        
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-success-desc { color: #9a9ba4; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-success-foot { color: #8a8b95; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-success-close-btn { background: #f4f4f6; color: #17171a; }
        :where(html.dark, html[data-theme="dark"], html[data-color-scheme="dark"], body.dark, body[data-theme="dark"]) .member-apply-widget-modal .member-apply-widget-success-close-btn:hover { background: #ffffff; }


        /* 0.0.94 卡片随波浪同步收短（外层裁剪、内层舞台尺寸不变，不触发快照重抓）+ 验证码格更高更方正 */
        .member-apply-widget-modal .member-apply-widget-modal-box.is-dw-morph {
          overflow: hidden !important;
        }
        .member-apply-widget-modal .member-apply-widget-code-boxes {
          max-width: 392px;
          margin-left: auto;
          margin-right: auto;
        }
        .member-apply-widget-modal .member-apply-widget-verify .member-apply-widget-code-boxes {
          max-width: 392px;
          margin-left: auto;
          margin-right: auto;
        }
        .member-apply-widget-modal .member-apply-widget-code-cell {
          height: 58px !important;
          font-size: 26px !important;
          border-radius: 13px !important;
        }
        .member-apply-widget-modal .member-apply-widget-code-ring { border-radius: 14px; }
        @media (max-width: 520px) {
          .member-apply-widget-modal .member-apply-widget-code-boxes,
          .member-apply-widget-modal .member-apply-widget-verify .member-apply-widget-code-boxes { max-width: 100%; }
          .member-apply-widget-modal .member-apply-widget-code-cell { height: 50px !important; font-size: 23px !important; }
        }

      </style>
    `;

    document.head.insertAdjacentHTML('beforeend', style);
    document.body.insertAdjacentHTML('beforeend', html);

    modal = document.getElementById('memberApplyModal');
    form = document.getElementById('memberApplyForm');
    tip = document.getElementById('ma-tip');
    submitBtn = document.getElementById('ma-submit');
    // 严格 CSP 下不能依赖内联 onclick/onsubmit，这里统一用 addEventListener 绑定
    if (form) {
      form.addEventListener('submit', function(e) { e.preventDefault(); });
    }
    var closeBtnEl = modal ? modal.querySelector('.member-apply-widget-modal-close') : null;
    if (closeBtnEl) {
      closeBtnEl.addEventListener('click', function() {
        if (window.MemberApplyWidget && window.MemberApplyWidget.close) {
          window.MemberApplyWidget.close();
        }
      });
    }
    var qrUploadBtnEl = document.getElementById('ma-qrUploadBtn');
    var qrFileEl = document.getElementById('ma-qrFile');
    if (qrUploadBtnEl && qrFileEl) {
      qrUploadBtnEl.addEventListener('click', function() { qrFileEl.click(); });
    }
    if (qrFileEl) {
      qrFileEl.addEventListener('change', function() { parseQrCode(qrFileEl); });
    }
    if (submitBtn) {
      submitBtn.addEventListener('click', function() { submitForm(); });
    }
    groupSelect = document.getElementById('ma-groupName');
    groupTrigger = document.getElementById('ma-groupName-trigger');
    groupLabel = document.getElementById('ma-groupName-label');
    groupMenu = document.getElementById('ma-groupName-menu');
    captchaRow = document.getElementById('ma-captchaRow');
    captchaImage = document.getElementById('ma-captchaImage');
    captchaHint = document.getElementById('ma-captchaHint');
    captchaInput = document.getElementById('ma-captchaCode');
    if (captchaInput) {
      captchaInput.addEventListener('input', syncCaptchaMaxLength);
      captchaInput.addEventListener('paste', handleCaptchaPaste);
      syncCaptchaMaxLength();
    }
    var captchaRefresh = document.getElementById('ma-captchaRefresh');
    if (captchaRefresh) {
      captchaRefresh.addEventListener('click', function() { loadCaptcha(true); });
    }
    var heroAvatarImg = document.getElementById('ma-heroAvatar');
    if (heroAvatarImg) {
      heroAvatarImg.addEventListener('error', function() {
        heroAvatarImg.hidden = true;
        var heroSvg = document.getElementById('ma-heroIcon');
        if (heroSvg) heroSvg.style.display = '';
      });
    }
    var heroQqInput = document.getElementById('ma-qq');
    if (heroQqInput) heroQqInput.addEventListener('input', function() { syncHeroAvatar(); });
    var nameInputEl = document.getElementById('ma-displayName');
    if (nameInputEl) {
      nameInputEl.addEventListener('blur', function() {
        if ((nameInputEl.value || '').trim()) setNameRowCollapsed(true);
        else { nameRowCollapsed = false; syncNameRowUi(); }
      });
      nameInputEl.addEventListener('keydown', function(e) {
        if (e.key === 'Enter') {
          e.preventDefault();
          if ((nameInputEl.value || '').trim()) { setNameRowCollapsed(true); nameInputEl.blur(); }
          else nameInputEl.blur();
        }
      });
      nameInputEl.addEventListener('input', function() {
        if (!(nameInputEl.value || '').trim() && nameRowCollapsed) {
          nameRowCollapsed = false;
          syncNameRowUi();
        }
      });
    }
    var heroTitleEl = document.getElementById('memberApplyTitle');
    if (heroTitleEl) {
      heroTitleEl.addEventListener('click', function() {
        if (!nameRowCollapsed) return;
        setNameRowCollapsed(false);
        if (nameInputEl) {
          nameInputEl.focus();
          var len = (nameInputEl.value || '').length;
          try { nameInputEl.setSelectionRange(len, len); } catch (err) {}
        }
      });
    }
    var linkInputEl = document.getElementById('ma-qqFriendLink');
    if (linkInputEl) {
      var onLinkChange = function() { syncLinkUploadBtn(); syncQqAutoState(); };
      linkInputEl.addEventListener('input', onLinkChange);
      linkInputEl.addEventListener('change', onLinkChange);
      linkInputEl.addEventListener('blur', onLinkChange);
    }
    verifyView = document.getElementById('ma-verifyView');
    dwStage = modal ? modal.querySelector('.maw-dw-stage') : null;
    dwContent = modal ? modal.querySelector('.maw-dw-content') : null;
    dwRevealed = modal ? modal.querySelector('.maw-dw-revealed') : null;
    verifyEmailEl = document.getElementById('ma-verifyEmail');
    verifyTip = document.getElementById('ma-verifyTip');
    emailInput = createCodeInput(document.getElementById('ma-emailBoxes'), {
      numeric: true,
      // 输满 6 位自动提交，和晚安计划的验证码弹窗同一个手感
      onComplete: function() { if (!verifying) confirmEmailCode(); }
    });
    verifyCaptchaRow = document.getElementById('ma-verifyCaptcha');
    verifyCaptchaInput = document.getElementById('ma-verifyCaptchaCode');
    verifyCaptchaImg = document.getElementById('ma-verifyCaptchaImg');
    var verifyCaptchaRefresh = document.getElementById('ma-verifyCaptchaRefresh');
    if (verifyCaptchaRefresh) {
      verifyCaptchaRefresh.addEventListener('click', function() { loadVerifyCaptcha(); });
    }
    resendBtn = document.getElementById('ma-resend');
    confirmBtn = document.getElementById('ma-confirm');
    backBtn = document.getElementById('ma-back');
    verifyFooter = document.getElementById('ma-verifyFooter');
    applySuccessEl = document.getElementById('ma-applySuccess');
    verifyHeaderEl = document.getElementById('ma-verifyHeader');
    var successDoneBtn = document.getElementById('ma-successDone');
    if (successDoneBtn) successDoneBtn.addEventListener('click', function() { window.MemberApplyWidget.close(); });
    if (resendBtn) {
      resendBtn.addEventListener('click', function() {
        if (!resendBtn.disabled) resendEmailCode();
      });
    }
    if (confirmBtn) confirmBtn.addEventListener('click', function() { confirmEmailCode(); });
    if (backBtn) backBtn.addEventListener('click', function() { reverseDwView(); });
    // 手贴链接时也自动识别：change 管粘贴/回车，blur 管慢慢敲完点走
    var linkInput = document.getElementById('ma-qqFriendLink');
    if (linkInput) {
      // 粘贴「点击链接加我为QQ好友：https://qm.qq.com/q/xxx」这类整段文字时，
      // 等浏览器填完再清洗成纯链接，然后立刻去识别 QQ 号
      linkInput.addEventListener('paste', function() {
        setTimeout(function() {
          var cleaned = extractQqLink(linkInput.value);
          if (cleaned) { linkInput.value = cleaned; syncLinkUploadBtn(); }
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
    ensureDwController();
  }

  // ===== 自定义下拉：展示层，值与隐藏 <select> 同步 =====
  // ===== 六格验证码：图片码和邮箱码共用同一套 =====
  // 每格是一个 input，但「框」不是格子自己的边框，而是单独一层 ring 跟着焦点滑过去：
  // 用 :focus 边框的话每次换格都是闪现，连贯感就没了。
  function createCodeInput(boxesEl, options) {
    if (!boxesEl) return null;
    var opts = options || {};
    var numeric = opts.numeric !== false;
    var cells = [].slice.call(boxesEl.querySelectorAll('.member-apply-widget-code-cell'));
    if (!cells.length) return null;
    var ring = boxesEl.querySelector('.member-apply-widget-code-ring');
    var ringPlaced = false;
    var reduceMotion = window.matchMedia
      && window.matchMedia('(prefers-reduced-motion: reduce)').matches;

    function moveRing(instant) {
      if (!ring) return;
      var cell = document.activeElement;
      if (cells.indexOf(cell) < 0) return;
      var w = cell.offsetWidth;
      var h = cell.offsetHeight;
      if (!w || !h) return;
      var jump = instant || !ringPlaced;
      if (jump) ring.style.transition = 'none';
      ring.style.transform = 'translate(' + cell.offsetLeft + 'px,' + cell.offsetTop + 'px)';
      ring.style.width = w + 'px';
      ring.style.height = h + 'px';
      boxesEl.classList.add('has-focus');
      ringPlaced = true;
      if (jump) { void ring.offsetWidth; ring.style.transition = ''; }
    }

    function hideRing() {
      boxesEl.classList.remove('has-focus');
      ringPlaced = false;
    }

    function getValue() {
      return cells.map(function(cell) { return cell.value || ''; }).join('');
    }

    function setError(on) {
      boxesEl.classList.remove('err');
      if (on) { void boxesEl.offsetWidth; boxesEl.classList.add('err'); }
    }

    function clear() {
      cells.forEach(function(cell) { cell.value = ''; cell.classList.remove('pop'); });
      setError(false);
    }

    function focusFirst() {
      if (cells[0]) cells[0].focus();
    }

    /** 只留一个合法字符：数字码只收 0-9，图片码收字母数字并转大写。 */
    function normalize(raw) {
      var text = String(raw == null ? '' : raw);
      return numeric
        ? text.replace(/\D/g, '')
        : text.replace(/[^0-9a-zA-Z]/g, '').toUpperCase();
    }

    function pop(cell, delay) {
      if (reduceMotion) return;
      var run = function() {
        cell.classList.remove('pop');
        void cell.offsetWidth;
        cell.classList.add('pop');
      };
      if (delay) { setTimeout(run, delay); } else { run(); }
    }

    cells.forEach(function(cell, index) {
      function place(value) {
        cell.value = value;
        pop(cell);
        setError(false);
        if (index < cells.length - 1) cells[index + 1].focus();
        var full = getValue();
        if (full.length === cells.length && opts.onComplete) opts.onComplete(full);
        else if (opts.onChange) opts.onChange(full);
      }

      cell.addEventListener('input', function() {
        var value = normalize(cell.value);
        if (value) { place(value.slice(-1)); return; }
        cell.value = '';
        setError(false);
        if (opts.onChange) opts.onChange(getValue());
      });

      cell.addEventListener('keydown', function(e) {
        // maxlength=1 的格子已有内容时浏览器不再插入，数字键在这里手动覆盖
        if (e.key.length === 1) {
          var typed = normalize(e.key);
          if (typed) { e.preventDefault(); place(typed); return; }
        }
        if (e.key === 'Backspace' && !cell.value && index > 0) {
          cells[index - 1].value = '';
          cells[index - 1].focus();
          e.preventDefault();
          if (opts.onChange) opts.onChange(getValue());
        } else if (e.key === 'ArrowLeft' && index > 0) {
          cells[index - 1].focus();
        } else if (e.key === 'ArrowRight' && index < cells.length - 1) {
          cells[index + 1].focus();
        } else if (e.key === 'Enter' && opts.onEnter) {
          opts.onEnter();
        }
      });

      cell.addEventListener('paste', function(e) {
        var text = (e.clipboardData || window.clipboardData).getData('text') || '';
        var cleaned = normalize(text).slice(0, cells.length);
        if (!cleaned) return;
        e.preventDefault();
        cells.forEach(function(item, i) { item.value = cleaned.charAt(i) || ''; });
        // 逐格错开 28ms 弹入，像数字依次落格
        cells.forEach(function(item, i) {
          if (item.value) pop(item, i * 28);
        });
        setError(false);
        cells[Math.min(cleaned.length, cells.length) - 1].focus();
        if (cleaned.length === cells.length && opts.onComplete) opts.onComplete(getValue());
        else if (opts.onChange) opts.onChange(getValue());
      });

      // 聚焦时不选中文本（会出蓝色选中块），把不可见光标收在末尾
      cell.addEventListener('focus', function() {
        try {
          var n = cell.value.length;
          cell.setSelectionRange(n, n);
        } catch (err) {}
        moveRing();
      });
    });

    boxesEl.addEventListener('focusout', function() {
      setTimeout(function() {
        if (cells.indexOf(document.activeElement) < 0) hideRing();
      }, 0);
    });

    window.addEventListener('resize', function() {
      if (cells.indexOf(document.activeElement) >= 0) moveRing(true);
    });

    return {
      cells: cells,
      element: boxesEl,
      getValue: getValue,
      clear: clear,
      setError: setError,
      focusFirst: focusFirst,
      moveRing: moveRing,
      hideRing: hideRing
    };
  }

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
      groupLabel.textContent = text || '';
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
    if (groupsLoaded) {
      if (groupSelect && groupSelect.options.length) {
        if (groupSelect.selectedIndex < 0) groupSelect.selectedIndex = 0;
        setGroupSelectValue(groupSelect.options[groupSelect.selectedIndex].value);
      }
      return;
    }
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
        if (groupSelect.options.length) {
          if (groupSelect.selectedIndex < 0) groupSelect.selectedIndex = 0;
          setGroupSelectValue(groupSelect.options[groupSelect.selectedIndex].value);
        }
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
        setGroupHint('', '');
        closeGroupMenu();
        var schoolInput = document.getElementById('ma-school');
        if (schoolInput) schoolInput.focus();
      });
      groupMenu.appendChild(item);
    });
  }

  function setCaptchaHint(msg, type) {
    if (!captchaHint) return;
    captchaHint.className = 'member-apply-widget-form-hint' + (type ? ' is-' + type : '');
    captchaHint.textContent = msg;
  }

  function showCaptchaRow(visible) {
    if (!captchaRow || !captchaInput) return;
    captchaRow.hidden = !visible;
    captchaInput.required = !!visible;
    if (!visible) captchaInput.value = '';
  }

  /* 图形码默认最多 6 位（与服务端 ANSWER_LENGTH 对齐）；输入前 2 位与后台直通密码前 2 位一致（区分大小写）才放开到 24 位。
     删回不足 2 位或前两位不再匹配时收回 6 位并截断多余字符。 */
  var CAPTCHA_NORMAL_LENGTH = 6;
  function syncCaptchaMaxLength() {
    if (!captchaInput) return;
    var val = captchaInput.value || '';
    var unlocked = officialPrefix.length >= 2 && val.length >= 2 && val.slice(0, 2) === officialPrefix;
    if (!unlocked && val.length > CAPTCHA_NORMAL_LENGTH) {
      captchaInput.value = val.slice(0, CAPTCHA_NORMAL_LENGTH);
    }
    captchaInput.setAttribute('maxlength', unlocked ? '24' : String(CAPTCHA_NORMAL_LENGTH));
  }

  /* 粘贴特殊处理：浏览器会先按当前 maxlength=6 截断粘贴文本，导致完整直通密码只剩 6 位。
     在这里手动接管粘贴，先判断粘贴内容前两位再决定保留 6 位还是 24 位。 */
  function handleCaptchaPaste(e) {
    if (!captchaInput) return;
    var clipboard = e.clipboardData || window.clipboardData;
    if (!clipboard) return;
    var text = clipboard.getData('text');
    if (text == null) return;
    e.preventDefault();
    var raw = text.replace(/\s+/g, '');
    var canUnlock = officialPrefix.length >= 2 && raw.slice(0, 2) === officialPrefix;
    captchaInput.setAttribute('maxlength', canUnlock ? '24' : String(CAPTCHA_NORMAL_LENGTH));
    captchaInput.value = raw.slice(0, canUnlock ? 24 : CAPTCHA_NORMAL_LENGTH);
    captchaInput.dispatchEvent(new Event('input', { bubbles: true }));
    syncCaptchaMaxLength();
  }

  // 验证码接口不依赖 Cookie：challengeId 由前端保存并随表单回传，服务端校验后立即失效。
  function loadCaptcha(isRefresh) {
    if (!captchaRow || !captchaInput || captchaLoading) return;
    captchaLoading = true;
    if (isRefresh) captchaInput.value = '';
    syncCaptchaMaxLength();
    setCaptchaHint('正在获取验证码…');
    fetch(API_BASE + '/membersubmits/-/captcha?purpose=apply', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Accept': 'application/json' },
      cache: 'no-store'
    })
      .then(parseJsonResponse)
      .then(function(data) {
        captchaRequired = true;
        captchaChallengeId = (data && data.challengeId) || '';
        officialPrefix = (data && typeof data.officialPrefix === 'string') ? data.officialPrefix : '';
        if (captchaImage) captchaImage.src = data.image;
        showCaptchaRow(true);
        syncCaptchaMaxLength();
        setCaptchaHint((data && typeof data.warning === 'string') ? data.warning : '');
      })
      .catch(function(err) {
        captchaChallengeId = '';
        officialPrefix = '';
        syncCaptchaMaxLength();
        if (captchaImage) captchaImage.removeAttribute('src');
        if (err.status === 403 || err.status === 404 || err.status === 405) {
          // 站点未启用验证码，或服务端版本还没有该接口
          captchaRequired = false;
          showCaptchaRow(false);
          return;
        }
        captchaRequired = true;
        showCaptchaRow(true);
        setCaptchaHint('验证码获取失败：' + err.message + '，请点击图片重试。', 'error');
      })
      .finally(function() {
        captchaLoading = false;
      });
  }

  /** 重发邮箱码要先过一张新的图形码：发一次就作废，不能复用第一步那张。 */
  function loadVerifyCaptcha() {
    if (!verifyCaptchaImg || !verifyCaptchaRow) return;
    if (verifyCaptchaInput) verifyCaptchaInput.value = '';
    verifyCaptchaId = '';
    fetch(API_BASE + '/membersubmits/-/captcha?purpose=apply', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Accept': 'application/json' },
      cache: 'no-store'
    })
      .then(parseJsonResponse)
      .then(function(data) {
        verifyCaptchaId = (data && data.challengeId) || '';
        verifyCaptchaImg.src = data.image;
        verifyCaptchaRow.hidden = false;
        verifyMessage((data && typeof data.warning === 'string') ? data.warning : '');
      })
      .catch(function(err) {
        verifyMessage('图形验证码加载失败：' + err.message, 'error');
      });
  }

  function showTip(msg, type) {
    if (!tip) return;
    tip.className = 'member-apply-widget-form-tip member-apply-widget-form-tip-' + type;
    tip.textContent = msg;
  }

  function applyRowCollapse(row, inputEl, collapsed) {
    if (!row) return;
    row.classList.toggle('is-collapsed-row', collapsed);
    if (inputEl) {
      if (collapsed) {
        if (document.activeElement === inputEl) inputEl.blur();
        inputEl.setAttribute('tabindex', '-1');
      } else {
        inputEl.removeAttribute('tabindex');
      }
    }
  }

  function isQqCollapsed() {
    var linkInput = document.getElementById('ma-qqFriendLink');
    var qqInput = document.getElementById('ma-qq');
    if (!linkInput || !qqInput) return false;
    var linkVal = linkInput.value.trim();
    var qqVal = qqInput.value.trim();
    return !!(linkVal && qqVal && qqAutoFilled && qqVal === qqAutoFilled && resolvedLink && resolvedLink === linkVal);
  }

  function syncHeroSummary() {
    if (dwRevealedState) return; // 第二步邮箱视图由独立层展示
    var title = document.getElementById('memberApplyTitle');
    var sub = document.getElementById('memberApplySub');
    var nameInput = document.getElementById('ma-displayName');
    var qqInput = document.getElementById('ma-qq');
    var nameVal = nameInput ? nameInput.value.trim() : '';
    if (title) {
      title.textContent = (nameRowCollapsed && nameVal) ? nameVal : '申请加入成员';
      title.classList.toggle('is-name-editable', !!(nameRowCollapsed && nameVal));
      title.title = (nameRowCollapsed && nameVal) ? '点击修改账号名称' : '';
    }
    if (sub) {
      sub.textContent = isQqCollapsed() ? qqInput.value.trim() : '填写资料，申请加入成员公示';
    }
  }

  function syncQqAutoState() {
    var qqInput = document.getElementById('ma-qq');
    var row = qqInput ? qqInput.closest('.member-apply-widget-form-row') : null;
    var shouldCollapse = isQqCollapsed();
    applyRowCollapse(row, qqInput, shouldCollapse);
    syncHeroSummary();
  }

  function setNameRowCollapsed(collapsed) {
    var nameInput = document.getElementById('ma-displayName');
    if (collapsed && (!nameInput || !(nameInput.value || '').trim())) collapsed = false;
    nameRowCollapsed = !!collapsed;
    syncNameRowUi();
  }

  function syncNameRowUi() {
    var nameInput = document.getElementById('ma-displayName');
    var row = nameInput ? nameInput.closest('.member-apply-widget-form-row') : null;
    applyRowCollapse(row, nameInput, nameRowCollapsed);
    syncHeroSummary();
  }

  function syncLinkUploadBtn() {
    var linkInput = document.getElementById('ma-qqFriendLink');
    if (!linkInput) return;
    var row = linkInput.closest('.member-apply-widget-qq-row');
    if (row) row.classList.toggle('is-link-filled', !!linkInput.value.trim());
  }

  function isLocalApplyTest() {
    // 测试模式只在本地主机且显式带 ?mawTest=1 时启用：
    // 生产域名带该参数绝不能假装提交成功，否则会误导用户以为已提交
    var h = window.location.hostname || '';
    var isLocalHost = h === 'localhost' || h === '127.0.0.1' || h === '::1' || h === '[::1]';
    return isLocalHost && /[?&]mawTest=1(?:&|$)/.test(window.location.search || '');
  }

  function submitForm() {
    // 本地空提交测试：跳过必填校验，直接本地进入第二步预览，不发任何网络请求与邮件
    if (isLocalApplyTest()) {
      testPreviewSubmit = true;
      var tqq = form && form.qq ? form.qq.value.trim() : '';
      if (!/^\d{5,12}$/.test(tqq)) tqq = '123456789';
      pendingPayload = {
        displayName: (form.displayName.value || '').trim() || '测试成员',
        email: tqq + '@qq.com',
        school: (form.school.value || '').trim() || '测试大学',
        qq: tqq,
        qqFriendLink: extractQqLink(form.qqFriendLink.value) || null,
        groupName: form.groupName.value || ''
      };
      if (submitBtn) { submitBtn.disabled = false; submitBtn.textContent = '提交申请'; }
      openVerifyView({ email: tqq + '@qq.com' });
      playCardWaveTransition();
      return;
    }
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

    var payload = {
      displayName: form.displayName.value.trim(),
      email: qq + '@qq.com',
      school: form.school.value.trim(),
      qq: qq,
      qqFriendLink: extractQqLink(form.qqFriendLink.value) || null,
      groupName: form.groupName.value
    };

    // 验证码绑定规范化申请字段哈希：改了昵称/学校/分组/好友链接后必须重新取码
    var codePayload = {
      qq: qq,
      displayName: payload.displayName,
      school: payload.school,
      groupName: payload.groupName,
      qqFriendLink: payload.qqFriendLink
    };
    if (captchaRequired) {
      // 保留大小写：官方直通密码区分大小写；普通图形码服务端本身按忽略大小写比对
      var code = captchaInput ? captchaInput.value.trim() : '';
      if (code.length < CAPTCHA_NORMAL_LENGTH) {
        setCaptchaHint('请填写图片里的验证码', 'error');
        if (captchaInput) captchaInput.focus();
        return;
      }
      codePayload.captchaChallengeId = captchaChallengeId;
      codePayload.captchaCode = code;
    }
    pendingPayload = payload;

    submitBtn.disabled = true;
    submitBtn.textContent = '提交中...';
    tip.className = 'member-apply-widget-form-tip';
    tip.textContent = '';

    // main 后端：图形码在这一步校验并发邮箱码；命中后台官方直通密码时返回 officialBypass + 一次性票据，不发邮件
    fetch(API_BASE + '/membersubmits/-/send-apply-code', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
      body: JSON.stringify(codePayload)
    })
      .then(parseJsonResponse)
      .then(function(data) {
        if (data && data.officialBypass && data.ticket) {
          return submitOfficialBypass(qq + '@qq.com', data.ticket);
        }
        openVerifyView({ email: qq + '@qq.com' });
        playCardWaveTransition();
      })
      .catch(function(err) {
        showTip('发送验证码失败：' + err.message, 'error');
        if (/invalid-member-application-captcha$/.test(err.problemType || '')) {
          setCaptchaHint('验证码不正确，换一张再试', 'error');
          loadCaptcha(true);
        }
      })
      .finally(function() {
        submitBtn.disabled = false;
        submitBtn.textContent = '提交申请';
      });
  }

  function showApplied() {
    showTip('申请提交成功，等待管理员审核。', 'success');
    setTimeout(function() { window.MemberApplyWidget.close(); }, 1800);
  }

  // ===== 第二步：邮箱验证码 =====
  function openVerifyView(challenge) {
    resetVerifyToEntry();
    // 没有 applyToken 了，用 QQ 号当「这一份申请」的标记
    applyToken = (pendingPayload && pendingPayload.qq) || '';
    if (verifyEmailEl) verifyEmailEl.textContent = challenge.email || '你的 QQ 邮箱';
    if (verifyCaptchaRow) verifyCaptchaRow.hidden = true;
    verifyCaptchaId = '';
    if (verifyCaptchaInput) verifyCaptchaInput.value = '';
    if (verifyTip) {
      verifyTip.className = 'member-apply-widget-form-tip';
      verifyTip.textContent = '';
    }
    if (emailInput) emailInput.clear();
    // 每次进第二步先把兜底按钮收起来，只有自动提交出问题才露
    if (verifyFooter) verifyFooter.hidden = true;
    startResendCountdown(60);
  }

  // 立即（无波浪）切到表单或邮箱视图：供打开弹窗复位、提交完成、过期退回使用
  function setDwRevealedImmediate(on) {
    if (!on) resetVerifyToEntry();
    dwRevealedState = !!on;
    settleDwStageHeight(on);
    var ctrl = ensureDwController();
    if (ctrl) {
      try { ctrl.reset(); } catch (e) {}
    }
    applyFallbackDwView(on);
    if (on) {
      if (emailInput) setTimeout(function() {
        if (dwRevealedState && emailInput && (!verifyView || !verifyView.hidden)) emailInput.focusFirst();
      }, 180);
    } else if (!on) {
      syncHeroSummary();
    }
  }

  // 从邮箱视图用反向波浪收回到表单（「返回修改」）
  function reverseDwView() {
    resetVerifyToEntry();
    dwRevealedState = false;
    beginReverseBoxMorph();
    var ctrl = ensureDwController();
    if (ctrl) {
      try { ctrl.update(dwBaseOptions()); ctrl.reverse(); } catch (e) { applyFallbackDwView(false); }
    } else {
      applyFallbackDwView(false);
    }
    syncHeroSummary();
  }

  function verifyMessage(msg, type) {
    if (!verifyTip) return;
    verifyTip.className = 'member-apply-widget-form-tip member-apply-widget-form-tip-' + type;
    verifyTip.textContent = msg;
  }

  function startResendCountdown(seconds) {
    if (!resendBtn) return;
    if (resendTimer) clearInterval(resendTimer);
    var left = seconds;
    resendBtn.disabled = true;
    // 只留「59s」这种短计数，前面「没收到？」读起来才通顺
    resendBtn.textContent = left + 's';
    resendTimer = setInterval(function() {
      left -= 1;
      if (left <= 0) {
        clearInterval(resendTimer);
        resendTimer = null;
        resendBtn.disabled = false;
        resendBtn.textContent = '重新发送';
        return;
      }
      resendBtn.textContent = left + 's';
    }, 1000);
  }

  function resendEmailCode() {
    if (!applyToken) return;
    verifyMessage('', 'error');
    var codePayload = { qq: applyToken };
    if (captchaRequired) {
      var graphic = verifyCaptchaInput ? verifyCaptchaInput.value.trim().toUpperCase() : '';
      if (graphic.length < CAPTCHA_NORMAL_LENGTH || !verifyCaptchaId) {
        loadVerifyCaptcha();
        verifyMessage('重发要重新填一次图形验证码，填好后点「重新发送」。');
        if (verifyCaptchaInput) verifyCaptchaInput.focus();
        return;
      }
      codePayload.captchaChallengeId = verifyCaptchaId;
      codePayload.captchaCode = graphic;
    }
    resendBtn.disabled = true;
    resendBtn.textContent = '发送中...';
    fetch(API_BASE + '/membersubmits/-/send-apply-code', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
      body: JSON.stringify(codePayload)
    })
      .then(parseJsonResponse)
      .then(function() {
        if (verifyCaptchaRow) verifyCaptchaRow.hidden = true;
        verifyCaptchaId = '';
        if (verifyCaptchaInput) verifyCaptchaInput.value = '';
        if (emailInput) emailInput.clear();
        startResendCountdown(60);
        if (emailInput) emailInput.focusFirst();
      })
      .catch(function(err) {
        verifyMessage(err.message || '重发失败，请稍后再试。', 'error');
        if (captchaRequired) loadVerifyCaptcha();
        resendBtn.disabled = false;
        resendBtn.textContent = '重新发送';
      });
  }

  function clearSuccessTimers() {
    if (successCloseTimer) { clearTimeout(successCloseTimer); successCloseTimer = null; }
    if (successTickTimer) { clearInterval(successTickTimer); successTickTimer = null; }
  }

  function resetVerifyToEntry() {
    clearSuccessTimers();
    if (applySuccessEl) applySuccessEl.hidden = true;
    if (verifyHeaderEl) verifyHeaderEl.style.display = '';
    if (verifyView) { verifyView.hidden = false; verifyView.classList.remove('is-busy'); }
  }

  function setVerifyBusy(on) {
    if (verifyView) verifyView.classList.toggle('is-busy', !!on);
    if (verifyTip) {
      if (on) {
        verifyTip.className = 'member-apply-widget-form-tip member-apply-widget-verify-busy-tip';
        verifyTip.textContent = '正在验证并提交，请稍候…';
      } else if (verifyTip.classList.contains('member-apply-widget-verify-busy-tip')) {
        verifyTip.className = 'member-apply-widget-form-tip';
        verifyTip.textContent = '';
      }
    }
  }

  // 官方直通：票据直接换 APPROVED 入库，不发邮箱码、不播波浪，立即原地切到成功卡
  function submitOfficialBypass(emailText, ticket) {
    submitBtn.textContent = '正在提交...';
    var submitPayload = Object.assign({}, pendingPayload || {}, { code: '', challengeId: ticket });
    return fetch(API_BASE + '/membersubmits/-/submit', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
      body: JSON.stringify(submitPayload)
    })
      .then(parseJsonResponse)
      .then(function() {
        applyToken = '';
        pendingPayload = null;
        if (captchaInput) { captchaInput.value = ''; syncCaptchaMaxLength(); }
        setDwRevealedImmediate(true);
        applyToken = '';
        showVerifySuccess(emailText,
          '已自动审核通过，成功加入的邮件已发往 ' + emailText + '，请留意查收。');
      })
      .catch(function(err) {
        if (captchaInput) { captchaInput.value = ''; syncCaptchaMaxLength(); }
        showTip('提交失败：' + ((err && err.message) || '请稍后重试'), 'error');
      });
  }

  function showVerifySuccess(emailText, descText) {
    clearSuccessTimers();
    if (resendTimer) { clearInterval(resendTimer); resendTimer = null; }
    if (verifyView) { verifyView.classList.remove('is-busy'); verifyView.hidden = true; }
    if (verifyHeaderEl) verifyHeaderEl.style.display = 'none';
    if (verifyTip) { verifyTip.className = 'member-apply-widget-form-tip'; verifyTip.textContent = ''; }
    if (verifyFooter) verifyFooter.hidden = true;
    if (resendBtn) resendBtn.disabled = false;
    var desc = document.getElementById('ma-successDesc');
    if (desc) {
      desc.textContent = descText || ('审核结果会发往 ' + (emailText || '你的邮箱') + '，请留意查收。');
    }
    if (applySuccessEl) {
      applySuccessEl.hidden = false;
      applySuccessEl.classList.remove('is-entering');
      void applySuccessEl.offsetWidth;
      applySuccessEl.classList.add('is-entering');
    }
    settleDwStageHeight(true);
    var left = 3;
    var label = document.getElementById('ma-successCountdownText');
    if (label) label.textContent = left + ' 秒后自动关闭';
    successTickTimer = setInterval(function() {
      left -= 1;
      if (left < 1) { clearInterval(successTickTimer); successTickTimer = null; return; }
      if (label) label.textContent = left + ' 秒后自动关闭';
    }, 1000);
    successCloseTimer = setTimeout(function() {
      successCloseTimer = null;
      clearSuccessTimers();
      window.MemberApplyWidget.close();
    }, 3400);
  }

  function confirmEmailCode() {
    if (!applyToken || verifying) return;
    var code = emailInput ? emailInput.getValue() : '';
    if (code.length < 6) {
      if (emailInput) { emailInput.setError(true); emailInput.focusFirst(); }
      verifyMessage('请填完邮箱里的 6 位验证码', 'error');
      return;
    }
    if (testPreviewSubmit) {
      testPreviewSubmit = false;
      verifying = true;
      setVerifyBusy(true);
      setTimeout(function() {
        verifying = false;
        applyToken = '';
        pendingPayload = null;
        showVerifySuccess(verifyEmailEl ? verifyEmailEl.textContent : '',
          '本地测试模式：仅预览界面，未提交任何申请数据。');
      }, 420);
      return;
    }
    verifying = true;
    setVerifyBusy(true);
    if (confirmBtn) { confirmBtn.disabled = true; confirmBtn.textContent = '提交中...'; }
    if (verifyFooter) verifyFooter.hidden = true;
    var submitPayload = Object.assign({}, pendingPayload || {}, { code: code });
    fetch(API_BASE + '/membersubmits/-/submit', {
      method: 'POST',
      credentials: 'omit',
      headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
      body: JSON.stringify(submitPayload)
    })
      .then(parseJsonResponse)
      .then(function() {
        applyToken = '';
        pendingPayload = null;
        showVerifySuccess(verifyEmailEl ? verifyEmailEl.textContent : '');
      })
      .catch(function(err) {
        // 6 位数字 5 分钟有效，错误次数到上限后服务端会作废这份申请，只能重来
        setVerifyBusy(false);
        verifyMessage(err.message || '验证码错误，请重新输入。', 'error');
        // 自动提交没成功，把「返回修改 / 确认提交」露出来兜底
        if (verifyFooter) verifyFooter.hidden = false;
        if (emailInput) {
          emailInput.clear();
          emailInput.setError(true);
          emailInput.focusFirst();
        }
        if (/已过期|重新填写/.test(err.message || '')) {
          setDwRevealedImmediate(false);
          showTip('这次申请已过期，请重新提交申请表。', 'error');
        }
      })
      .finally(function() {
        verifying = false;
        if (confirmBtn) { confirmBtn.disabled = false; confirmBtn.textContent = '确认提交'; }
      });
  }

  function setGroupHint(msg, type) {
    var hint = document.getElementById('ma-groupHint');
    if (type === 'success' && msg) msg = String(msg).split('：')[0].split(':')[0];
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
    '山东': ['山东', '济南', '青岛', '曲阜', 'Shandong', 'Jinan', 'Qingdao', 'Qufu'],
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
    // 每次 open 都会调用这里：已绑定过就直接返回，避免监听累积
    if (schoolInput.dataset.mawSchoolBound === '1') return;
    schoolInput.dataset.mawSchoolBound = '1';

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
    for (var regionName in regionKeywords) {
      var keywords = regionKeywords[regionName];
      for (var i = 0; i < keywords.length; i++) {
        if (text.indexOf(keywords[i].toLowerCase()) !== -1) {
          return regionName;
        }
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
    syncHeroAvatar();
    syncQqAutoState();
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
    if (linkInput && linkInput.value.trim() !== value) { linkInput.value = value; syncLinkUploadBtn(); }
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
        syncQqAutoState();
        return null;
      })
      .catch(function() {
        setQrHint('链接识别失败，请手动填写 QQ 号。', 'is-error');
        syncQqAutoState();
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
            if (linkInput) { linkInput.value = code.data; syncLinkUploadBtn(); }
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

  // ===== 申请弹窗头部头像联动与 Distortion Wave 转场（0.0.76）=====
  function syncHeroAvatar() {
    var img = document.getElementById('ma-heroAvatar');
    var svg = document.getElementById('ma-heroIcon');
    var qqInput = document.getElementById('ma-qq');
    if (!img || !svg) return;
    var qq = qqInput ? String(qqInput.value || '').trim() : '';
    if (/^\d{5,12}$/.test(qq)) {
      var url = 'https://q1.qlogo.cn/g?b=qq&nk=' + qq + '&s=160';
      if (img.getAttribute('src') !== url) img.setAttribute('src', url);
      img.hidden = false;
      svg.style.display = 'none';
    } else {
      img.hidden = true;
      svg.style.display = '';
    }
  }

  var waveRafId = 0;
  var waveCanvasEl = null;
  var waveSource = null;

  // 捕获阶段记录「申请加入」按钮（页头按钮、悬浮按钮、任意 data-widget-open 入口）的点击位置
  document.addEventListener('click', function(e) {
    var target = e.target && e.target.closest ? e.target.closest('[data-widget-open="MemberApplyWidget"]') : null;
    if (!target) return;
    var rect = target.getBoundingClientRect();
    if (e.detail > 0 && e.clientX) {
      waveSource = { x: e.clientX, y: e.clientY };
    } else {
      waveSource = { x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 };
    }
  }, true);

  // ===== 原版 distortion-waves（npm distortion-waves v0.1.0 MIT）WaveController 驱动 =====
  // 双层 DOM（.maw-dw-content / .maw-dw-revealed）叠在卡片内 grid 1/1 中，均为不透明背景；
  // 引擎通过 SVG foreignObject 快照 → WebGL2 着色器做透镜弯曲、OkLab 色带、色差、边缘色晕与星点。

  function dwBaseOptions() {
    var box = document.querySelector('.member-apply-widget-modal-box');
    var radius = 30;
    if (box) radius = parseFloat(getComputedStyle(box).borderRadius) || 30;
    return {
      type: 'vertical',
      source: submitBtn || undefined,
      palette: 'colorful',
      cornerRadius: radius,
      waveStyle: {
        anticipation: 0.28,
        travel: 1.25,
        linger: -0.15,
        rimFade: 1.5,
        hairlineLinger: 0.1,
        hairlineFade: 1.35,
        particleLife: 1.35,
        returnSpeed: 1.45
      },
      prewarm: true,
      reducedMotion: 'system',
      onFinish: function(rev) {
        dwRevealedState = !!rev;
        if (rev) finalizeForwardBoxMorph();
        else { clearDwBoxMorph(); settleDwStageHeight(false); }
        if (rev && dwRevealedState && emailInput) {
          setTimeout(function() { if (dwRevealedState && emailInput) emailInput.focusFirst(); }, 80);
        }
      }
    };
  }

  function dwModalBox() {
    return modal ? modal.querySelector('.member-apply-widget-modal-box') : null;
  }

  function dwBoxBorderY(box) {
    var cs = getComputedStyle(box);
    return (parseFloat(cs.borderTopWidth) || 0) + (parseFloat(cs.borderBottomWidth) || 0);
  }

  // 测量邮箱视图自然高度：临时给舞台加 align-self:start（同步读写，不绘制到屏幕）
  function measureVerifyStageHeight() {
    if (!dwStage || !dwRevealed) return 328;
    var prevTransition = dwStage.style.transition;
    var hadClass = dwStage.classList.contains('is-settled-verify');
    var prevHeight = dwStage.style.height;
    dwStage.style.transition = 'none';
    dwStage.classList.add('is-settled-verify');
    dwStage.style.height = '';
    var vh = Math.max(dwRevealed.offsetHeight, dwRevealed.scrollHeight);
    dwStage.classList.toggle('is-settled-verify', hadClass);
    dwStage.style.height = prevHeight;
    dwStage.style.transition = prevTransition;
    return vh > 80 ? Math.round(vh) : 328;
  }

  function clearDwBoxMorph() {
    if (dwBoxMorphTimer) { clearTimeout(dwBoxMorphTimer); dwBoxMorphTimer = null; }
    var box = dwModalBox();
    if (!box) return;
    box.classList.remove('is-dw-morph');
    box.style.transition = '';
    box.style.height = '';
    box.style.overflow = '';
  }

  // 波浪开始：舞台保持表单自然高度（WebGL 几何与快照尺寸全程不变），外层卡片边框随波浪同步向下收紧
  function beginForwardBoxMorph() {
    var box = dwModalBox();
    if (!box || !dwStage) return false;
    clearDwBoxMorph();
    var startH = box.getBoundingClientRect().height;
    var vh = measureVerifyStageHeight();
    var targetH = vh + dwBoxBorderY(box);
    if (Math.abs(startH - targetH) < 6) return false;
    box.style.transition = 'none';
    box.style.height = startH + 'px';
    box.classList.add('is-dw-morph');
    void box.offsetHeight;
    box.style.transition = 'height 1220ms cubic-bezier(0.4, 0, 0.2, 1) 60ms';
    box.style.height = Math.round(targetH) + 'px';
    dwBoxMorphTimer = setTimeout(function() {
      dwBoxMorphTimer = null;
      finalizeForwardBoxMorph();
    }, 1360);
    return true;
  }

  // 卡片外框已收拢到位，再把舞台内高瞬时换成邮箱自然高（可见区域完全重合，零跳变）
  function finalizeForwardBoxMorph() {
    if (!dwStage) return;
    var box = dwModalBox();
    if (box && box.classList.contains('is-dw-morph')) {
      var vh = measureVerifyStageHeight();
      dwStage.style.transition = 'none';
      dwStage.classList.add('is-settled-verify');
      dwStage.style.height = vh + 'px';
      void dwStage.offsetHeight;
    }
    clearDwBoxMorph();
    if (dwStage) {
      void dwStage.offsetHeight;
      dwStage.style.transition = '';
    }
  }

  // 反向返回：舞台先恢复表单自然尺寸，外层卡片从当前高度平滑撑开包住表单
  function beginReverseBoxMorph() {
    if (dwBoxMorphTimer) { clearTimeout(dwBoxMorphTimer); dwBoxMorphTimer = null; }
    var box = dwModalBox();
    if (!box || !dwStage) return;
    var curBoxH = box.getBoundingClientRect().height;
    dwStage.style.transition = 'none';
    dwStage.classList.remove('is-settled-verify');
    dwStage.style.height = '';
    box.classList.remove('is-dw-morph');
    box.style.transition = 'none';
    box.style.height = '';
    box.style.overflow = '';
    void box.offsetHeight;
    var naturalBoxH = box.offsetHeight;
    if (naturalBoxH > curBoxH + 6) {
      box.style.height = Math.round(curBoxH) + 'px';
      box.classList.add('is-dw-morph');
      void box.offsetHeight;
      box.style.transition = 'height 680ms cubic-bezier(0.4, 0, 0.2, 1)';
      box.style.height = Math.round(naturalBoxH) + 'px';
      dwBoxMorphTimer = setTimeout(function() {
        dwBoxMorphTimer = null;
        box.style.transition = 'none';
        box.style.height = '';
        box.classList.remove('is-dw-morph');
        box.style.overflow = '';
        void box.offsetHeight;
        box.style.transition = '';
      }, 740);
    }
    void dwStage.offsetHeight;
    dwStage.style.transition = '';
  }

  function settleDwStageHeight(settledVerify) {
    if (!dwStage) return;
    if (!settledVerify) {
      dwStage.classList.remove('is-settled-verify');
      dwStage.style.height = '';
      return;
    }
    dwStage.classList.add('is-settled-verify');
    var vh = dwRevealed ? Math.max(dwRevealed.offsetHeight, dwRevealed.scrollHeight) : 0;
    if (vh > 80) dwStage.style.height = Math.round(vh) + 'px';
  }

  function resetDwStageHeightImmediate() {
    if (dwBoxMorphTimer) { clearTimeout(dwBoxMorphTimer); dwBoxMorphTimer = null; }
    clearDwBoxMorph();
    if (!dwStage) return;
    dwStage.style.transition = 'none';
    dwStage.classList.remove('is-settled-verify');
    dwStage.style.height = '';
    void dwStage.offsetHeight;
    dwStage.style.transition = '';
  }

  function applyFallbackDwView(on) {
    if (!dwContent || !dwRevealed) return;
    var a = on ? '0' : '1';
    var b = on ? '1' : '0';
    dwContent.style.opacity = a;
    dwContent.style.pointerEvents = on ? 'none' : '';
    dwRevealed.style.opacity = b;
    dwRevealed.style.pointerEvents = on ? '' : 'none';
    dwContent.toggleAttribute('inert', !!on);
    dwRevealed.toggleAttribute('inert', !on);
  }

  function ensureDwController() {
    if (dwCtrl) return dwCtrl;
    if (!dwStage || !dwContent || !dwRevealed) return null;
    var core = window.DistortionWaveCore;
    if (!core || !core.WaveController) return null;
    try {
      dwCtrl = new core.WaveController(dwStage, dwContent, dwRevealed);
      dwCtrl.update(Object.assign({ revealed: false }, dwBaseOptions()));
    } catch (e) {
      dwCtrl = null;
    }
    return dwCtrl;
  }

  function playCardWaveTransition() {
    var ctrl = ensureDwController();
    resetDwStageHeightImmediate();
    beginForwardBoxMorph();
    dwRevealedState = true;
    if (ctrl) {
      try {
        ctrl.update(dwBaseOptions());
        ctrl.play({ source: submitBtn || undefined });
        // 保险：若浏览器环境异常未触发 onFinish，2100ms 后兜底把焦点交给验证码格
        setTimeout(function() {
          if (dwRevealedState && emailInput && !ctrl.debug.running) {
            var active = document.activeElement;
            if (active && active.closest && active.closest('#ma-verifyView')) return;
            emailInput.focusFirst();
          }
        }, 2100);
        return;
      } catch (e) {}
    }
    applyFallbackDwView(true);
    finalizeForwardBoxMorph();
    if (emailInput) setTimeout(function() { if (emailInput) emailInput.focusFirst(); }, 300);
  }

  function stopCardWaveTransition() {
    resetDwStageHeightImmediate();
    if (dwCtrl) {
      try { dwCtrl.reset(); } catch (e) {}
    }
    dwRevealedState = false;
    applyFallbackDwView(false);
  }

  function doOpenApplyModal(fromWave) {
      if (!modal) createModal();
      if (form) form.reset();
      testPreviewSubmit = false;
      nameRowCollapsed = false;
      syncLinkUploadBtn();
      syncQqAutoState();
      syncNameRowUi();
      if (tip) {
        tip.className = 'member-apply-widget-form-tip';
        tip.textContent = '';
      }
      setGroupHint('', '');
      qqAutoFilled = '';
      resolvedLink = '';
      pendingResolve = null;
      submitResolved = false;
      setQrHint('', '');
      captchaChallengeId = '';
      captchaRequired = false;
      showCaptchaRow(false);
      applyToken = '';
      pendingPayload = null;
      verifyCaptchaId = '';
      if (verifyCaptchaRow) verifyCaptchaRow.hidden = true;
      verifying = false;
      if (resendTimer) {
        clearInterval(resendTimer);
        resendTimer = null;
      }
      if (emailInput) emailInput.clear();
      if (verifyFooter) verifyFooter.hidden = true;
      if (verifyTip) {
        verifyTip.className = 'member-apply-widget-form-tip';
        verifyTip.textContent = '';
      }
      setDwRevealedImmediate(false);
      syncHeroAvatar();
      var heroImg = document.getElementById('ma-heroAvatar');
      if (heroImg) heroImg.removeAttribute('src');
      if (closeTimer) {
        clearTimeout(closeTimer);
        closeTimer = null;
      }
      modal.classList.remove('is-closing', 'is-open', 'is-wave-reveal');
      if (fromWave) {
        void modal.offsetWidth;
        modal.classList.add('is-wave-reveal');
      }
      modal.classList.add('is-open');
      document.body.style.overflow = 'hidden';
      loadGroups();
      if (groupsLoaded && groupSelect && groupSelect.options.length) {
        groupSelect.selectedIndex = 0;
        setGroupSelectValue(groupSelect.options[0].value);
      }
      loadCaptcha(false);
      setupSchoolListener();
  }

  window.MemberApplyWidget = {
    open: function() {
      waveSource = null;
      doOpenApplyModal(false);
    },

    close: function() {
      if (!modal) return;
      // 已经在关的过程里就别再排一次：只允许右上角关闭按钮（及提交成功态自动关闭）触发关闭
      if (closeTimer || !modal.classList.contains('is-open')) {
        return;
      }
      stopCardWaveTransition();
      modal.classList.remove('is-open', 'is-wave-reveal');
      modal.classList.add('is-closing');
      // 重发倒计时不能跟着弹窗留在后台空转，关掉就停
      if (resendTimer) {
        clearInterval(resendTimer);
        resendTimer = null;
      }
      // 先播退场再真正收起；页面滚动锁定也留到这一刻再放开，否则遮罩淡出的同时底页会跟着回弹。
      // 200ms 而不是贴着动画的 160ms：动画是加类后下一帧才开始跑的，
      // 卡 170ms 会在透明度还剩 0.1 时就把元素 display:none，最后一下变成「跳掉」而不是淡完
      closeTimer = setTimeout(function() {
        modal.classList.remove('is-closing');
        document.body.style.overflow = '';
        closeTimer = null;
      }, 200);
    },

    submit: function() {
      submitForm();
    },

    parseQrCode: parseQrCode,
    autoSelectGroup: autoSelectGroup,
    __mawInstalled: true
  };


})(window);
