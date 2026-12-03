<script setup lang="ts">
// 精致团队协作与 AI 助手矢量插画组件
</script>

<template>
  <div class="auth-illustration-wrap" aria-hidden="true">
    <!-- SVG 核心插画：团队协作与 AI 助手 -->
    <svg
      class="auth-illustration-svg"
      viewBox="0 0 540 360"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
    >
      <defs>
        <!-- 基础渐变 -->
        <linearGradient id="illDeskGrad" x1="0" y1="0" x2="540" y2="0" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stop-color="var(--color-border)" stop-opacity="0.15" />
          <stop offset="50%" stop-color="var(--color-border-strong)" stop-opacity="0.45" />
          <stop offset="100%" stop-color="var(--color-border)" stop-opacity="0.15" />
        </linearGradient>
        <linearGradient id="illBoardBg" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stop-color="var(--color-surface-raised)" />
          <stop offset="100%" stop-color="var(--color-surface)" />
        </linearGradient>
        <filter id="illShadow" x="-20%" y="-20%" width="140%" height="140%" filterUnits="userSpaceOnUse">
          <feDropShadow dx="0" dy="6" stdDeviation="9" flood-color="var(--color-text)" flood-opacity="0.07" />
        </filter>
      </defs>

      <!-- 地面光环与基座投影 -->
      <ellipse cx="270" cy="326" rx="230" ry="18" fill="url(#illDeskGrad)" />
      <ellipse cx="270" cy="326" rx="140" ry="8" fill="var(--color-border-strong)" opacity="0.22" />

      <!-- 背景白板/交互协作大屏 -->
      <g filter="url(#illShadow)" class="board-group">
        <rect x="70" y="52" width="220" height="150" rx="10" fill="url(#illBoardBg)" stroke="var(--color-border)" stroke-width="1.5" />
        <!-- 白板顶部工具条 -->
        <rect x="70" y="52" width="220" height="24" rx="14" fill="var(--color-page)" />
        <circle cx="86" cy="64" r="3" fill="var(--color-border-strong)" />
        <circle cx="98" cy="64" r="3" fill="var(--color-border-strong)" />
        <circle cx="110" cy="64" r="3" fill="var(--color-border-strong)" />
        <rect x="130" y="60" width="80" height="8" rx="4" fill="var(--color-border-strong)" opacity="0.6" />

        <!-- 白板内的甘特与路线构架图草图 -->
        <!-- 列 1 -->
        <rect x="88" y="90" width="48" height="18" rx="3" fill="var(--color-primary-soft)" stroke="var(--el-color-primary-light-7)" />
        <rect x="94" y="95" width="28" height="4" rx="2" fill="var(--color-primary)" />
        <rect x="94" y="101" width="18" height="3" rx="1.5" fill="var(--color-border-strong)" />

        <!-- 列 2 连接箭头 -->
        <path d="M138 99 H152" stroke="var(--color-border-strong)" stroke-dasharray="2 2" stroke-width="1.5" />
        <rect x="154" y="86" width="60" height="24" rx="3" fill="var(--color-success-soft)" stroke="var(--color-success)" />
        <rect x="160" y="92" width="36" height="4" rx="2" fill="var(--color-success)" />
        <rect x="160" y="99" width="44" height="4" rx="2" fill="var(--color-success)" />

        <!-- 列 3 下层任务 -->
        <path d="M184 112 V128 H120" stroke="var(--color-border-strong)" stroke-dasharray="2 2" stroke-width="1.5" />
        <rect x="88" y="124" width="70" height="20" rx="3" fill="var(--color-info-soft)" stroke="var(--color-info)" />
        <rect x="94" y="130" width="42" height="4" rx="2" fill="var(--color-info)" />
        <rect x="94" y="136" width="24" height="3" rx="1.5" fill="var(--color-border-strong)" />

        <!-- 里程碑标记 -->
        <path d="M246 110 L256 122 L246 134 L236 122 Z" fill="var(--color-warning)" opacity="0.9" />
        <circle cx="246" cy="122" r="3" fill="#FFFFFF" />

        <!-- 白板支架 -->
        <line x1="120" y1="202" x2="105" y2="320" stroke="var(--color-border-strong)" stroke-width="4" stroke-linecap="round" />
        <line x1="240" y1="202" x2="255" y2="320" stroke="var(--color-border-strong)" stroke-width="4" stroke-linecap="round" />
      </g>

      <!-- 角色 1：站在白板前的项目规划者（女） -->
      <g class="character-planner" filter="url(#illShadow)">
        <!-- 腿部与鞋子 -->
        <path d="M196 248 L194 316 L184 318 L184 324 L204 324 L204 248 Z" fill="var(--color-text)" />
        <path d="M214 248 L218 316 L226 318 L226 324 L208 324 L206 248 Z" fill="var(--color-text-secondary)" />

        <!-- 躯干（米白外套与浅蓝内衬） -->
        <path d="M188 176 Q178 200 182 248 L224 248 Q228 200 218 176 Z" fill="var(--color-surface-raised)" stroke="var(--color-border)" stroke-width="1.5" />
        <path d="M198 178 L203 216 L208 178 Z" fill="var(--color-primary)" />

        <!-- 左手臂与指向白板的手势（持触控笔） -->
        <path d="M184 184 L162 152 L144 142" stroke="var(--color-surface-raised)" stroke-width="10" stroke-linecap="round" stroke-linejoin="round" />
        <path d="M184 184 L162 152 L144 142" stroke="var(--color-border)" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" />
        <!-- 触控手与手写笔 -->
        <circle cx="143" cy="141" r="5" fill="#FBCFE8" />
        <line x1="140" y1="145" x2="130" y2="134" stroke="var(--color-primary)" stroke-width="2.5" stroke-linecap="round" />

        <!-- 右手臂（自然微屈） -->
        <path d="M220 184 Q228 206 222 226" stroke="var(--color-surface-raised)" stroke-width="9" stroke-linecap="round" />

        <!-- 头部与面部 -->
        <ellipse cx="203" cy="150" rx="13" ry="15" fill="#FBCFE8" />
        <!-- 侧脸五官（专注微笑） -->
        <path d="M194 150 Q196 153 194 155" stroke="#9D174D" stroke-width="1.2" stroke-linecap="round" fill="none" />
        <circle cx="197" cy="148" r="1.5" fill="var(--color-text)" />

        <!-- 活力发型（深褐发马尾） -->
        <path d="M192 144 C192 134 212 132 216 142 C220 152 216 162 214 164 C208 164 204 160 196 158 Z" fill="#3B261D" />
        <!-- 马尾辫 -->
        <path d="M216 144 C228 140 236 150 232 168 C228 174 222 172 220 166 Z" fill="#3B261D" />
        <circle cx="216" cy="146" r="3" fill="var(--color-warning)" />
      </g>

      <!-- 角色 2：坐着的开发工程师与工学椅、工作桌 -->
      <g class="character-dev" filter="url(#illShadow)">
        <!-- 工作桌面 -->
        <rect x="330" y="240" width="130" height="12" rx="4" fill="var(--color-surface-raised)" stroke="var(--color-border)" stroke-width="1.5" />
        <line x1="344" y1="252" x2="340" y2="322" stroke="var(--color-border-strong)" stroke-width="4" stroke-linecap="round" />
        <line x1="446" y1="252" x2="450" y2="322" stroke="var(--color-border-strong)" stroke-width="4" stroke-linecap="round" />

        <!-- 工学椅靠背与气压杆 -->
        <path d="M304 196 C304 186 318 184 322 196 L324 266 H304 Z" fill="var(--color-text-secondary)" />
        <path d="M302 266 H334 V276 H302 Z" fill="var(--color-text-secondary)" rx="3" />
        <line x1="318" y1="276" x2="318" y2="316" stroke="var(--color-text-secondary)" stroke-width="6" stroke-linecap="round" />
        <line x1="298" y1="316" x2="338" y2="316" stroke="var(--color-text-secondary)" stroke-width="4" stroke-linecap="round" />

        <!-- 角色 2 躯干（极简藏蓝连帽卫衣） -->
        <path d="M312 214 C324 210 344 212 352 232 L344 274 H314 Z" fill="var(--color-text)" />
        <path d="M324 216 L332 234 L340 216 Z" fill="var(--color-text-secondary)" />

        <!-- 头部与现代黑框眼镜 -->
        <ellipse cx="334" cy="186" rx="12" ry="14" fill="#FED7AA" />
        <!-- 黑色短发 -->
        <path d="M322 186 C322 174 344 172 346 182 C348 188 346 194 340 196 C334 196 326 194 322 186 Z" fill="var(--color-text)" />
        <!-- 眼镜与面部微表情 -->
        <rect x="333" y="184" width="7" height="5" rx="1.5" stroke="var(--color-text)" stroke-width="1.2" fill="none" />
        <circle cx="336" cy="186" r="1.2" fill="var(--color-text)" />

        <!-- 手臂与敲击键盘动作 -->
        <path d="M336 226 L356 236 L376 236" stroke="var(--color-text)" stroke-width="8" stroke-linecap="round" stroke-linejoin="round" />
        <circle cx="377" cy="236" r="4" fill="#FED7AA" />

        <!-- 笔记本电脑（屏幕泛着代码荧光） -->
        <path d="M370 238 L392 238 L386 210 L366 212 Z" fill="var(--color-text)" />
        <rect x="368" y="213" width="20" height="23" fill="var(--color-primary-hover)" rx="1" />
        <!-- 代码高亮线条 -->
        <line x1="371" y1="217" x2="384" y2="217" stroke="var(--el-color-primary-light-3)" stroke-width="1.5" stroke-linecap="round" />
        <line x1="371" y1="222" x2="381" y2="222" stroke="var(--el-color-primary-light-5)" stroke-width="1.5" stroke-linecap="round" />
        <line x1="373" y1="227" x2="385" y2="227" stroke="var(--color-success)" stroke-width="1.5" stroke-linecap="round" />
        <line x1="371" y1="232" x2="379" y2="232" stroke="var(--color-warning)" stroke-width="1.5" stroke-linecap="round" />
        <!-- 笔记本底座 -->
        <polygon points="362,238 398,238 394,242 360,242" fill="var(--color-border-strong)" />

        <!-- 桌面小咖啡杯 -->
        <rect x="420" y="228" width="10" height="12" rx="2" fill="var(--color-surface-raised)" stroke="var(--color-border-strong)" stroke-width="1" />
        <path d="M430 231 C433 231 433 237 430 237" stroke="var(--color-border-strong)" stroke-width="1" fill="none" />
        <path d="M423 225 Q425 222 427 225" stroke="var(--color-border-strong)" stroke-width="1" stroke-linecap="round" fill="none" opacity="0.6" />
      </g>

      <!-- 友好克制的 AI 智能助手形象（悬浮在两人中央上方） -->
      <g class="ai-assistant">
        <!-- 悬浮智能外环轨线 -->
        <ellipse cx="280" cy="118" rx="34" ry="12" fill="none" stroke="var(--color-border-strong)" stroke-width="1.25" stroke-dasharray="5 4" opacity="0.7" />
        <circle cx="312" cy="116" r="3" fill="var(--el-color-primary-light-3)" />
        <circle cx="248" cy="120" r="2.5" fill="var(--el-color-primary-light-7)" />

        <!-- AI 助手核心主体 -->
        <rect x="260" y="96" width="40" height="42" rx="20" fill="var(--color-primary)" />
        <rect x="262" y="98" width="36" height="38" rx="18" fill="#FFFFFF" opacity="0.15" />

        <!-- 友善眼神屏（黑屏与智能笑眸） -->
        <rect x="267" y="106" width="26" height="16" rx="8" fill="var(--color-text)" />
        <circle cx="274" cy="114" r="2.5" fill="var(--el-color-primary-light-3)" />
        <circle cx="286" cy="114" r="2.5" fill="var(--el-color-primary-light-3)" />
        <path d="M277 117 Q280 119 283 117" stroke="var(--el-color-primary-light-3)" stroke-width="1.2" stroke-linecap="round" fill="none" />

        <!-- 顶部智能脉冲天线与灵感星芒 -->
        <line x1="280" y1="96" x2="280" y2="86" stroke="var(--color-primary)" stroke-width="2.5" stroke-linecap="round" />
        <circle cx="280" cy="84" r="4.5" fill="var(--el-color-primary-light-3)" />
        <!-- 闪光星点 -->
        <path d="M280 74 L282 78 L286 80 L282 82 L280 86 L278 82 L274 80 L278 78 Z" fill="var(--color-warning)" />

        <!-- 柔和向下投射的智能连接波纹 -->
        <path d="M268 144 Q280 152 292 144" stroke="var(--el-color-primary-light-5)" stroke-width="1.5" stroke-linecap="round" opacity="0.6" />
        <path d="M264 150 Q280 160 296 150" stroke="var(--el-color-primary-light-5)" stroke-width="1.2" stroke-linecap="round" opacity="0.3" />
      </g>
    </svg>

    <!-- 三个功能注释卡片 -->
    <div class="glass-card card-progress">
      <div class="card-icon icon-progress">
        <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2">
          <rect x="3" y="4" width="18" height="18" rx="2" ry="2"></rect>
          <line x1="16" y1="2" x2="16" y2="6"></line>
          <line x1="8" y1="2" x2="8" y2="6"></line>
          <line x1="3" y1="10" x2="21" y2="10"></line>
        </svg>
      </div>
      <div class="card-content">
        <div class="card-header-row">
          <span class="card-title">项目里程碑 · 冲刺</span>
          <span class="card-badge badge-success">推进中</span>
        </div>
        <div class="card-progress-bar">
          <div class="progress-fill" style="width: 82%;"></div>
        </div>
        <div class="card-meta">
          <span>82% 交付完成</span>
          <span>4 项前置依赖</span>
        </div>
      </div>
    </div>

    <div class="glass-card card-ai-plan">
      <div class="card-icon icon-ai">
        <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2">
          <path d="M12 2v4M12 18v4M4.93 4.93l2.83 2.83M16.24 16.24l2.83 2.83M2 12h4M18 12h4M4.93 19.07l2.83-2.83M16.24 7.76l2.83-2.83"></path>
        </svg>
      </div>
      <div class="card-content">
        <div class="card-header-row">
          <span class="card-title">AI 任务规划提案</span>
          <span class="card-badge badge-primary">写操作审批</span>
        </div>
        <p class="card-desc">自动拆解为 6 个开发子任务</p>
        <div class="card-status-line">
          <span class="status-dot"></span>
          <span>已通过人工审核</span>
        </div>
      </div>
    </div>

    <div class="glass-card card-knowledge">
      <div class="card-icon icon-doc">
        <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2">
          <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"></path>
          <polyline points="14 2 14 8 20 8"></polyline>
          <line x1="16" y1="13" x2="8" y2="13"></line>
          <line x1="16" y1="17" x2="8" y2="17"></line>
          <polyline points="10 9 9 9 8 9"></polyline>
        </svg>
      </div>
      <div class="card-content">
        <div class="card-header-row">
          <span class="card-title">知识库智能问答</span>
          <span class="card-badge badge-info">智能检索</span>
        </div>
        <div class="card-quote">
          <span>“依据《产品技术规格书》第 4.2 节已定位引用”</span>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.auth-illustration-wrap {
  position: relative;
  width: 100%;
  max-width: 520px;
  margin: 12px auto 0;
  user-select: none;
}

.auth-illustration-svg {
  width: 100%;
  height: auto;
  display: block;
  overflow: visible;
}

.glass-card {
  position: absolute;
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 14px;
  background: var(--color-surface-raised);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  box-shadow: 0 1px 3px rgba(28, 29, 26, 0.05);
  z-index: 2;
  pointer-events: none;
}

.card-progress {
  top: 8px;
  left: 0;
  width: 196px;
}

.card-ai-plan {
  top: 30px;
  right: 0;
  width: 208px;
}

.card-knowledge {
  bottom: 18px;
  right: 0;
  width: 216px;
}

/* 图标样式 */
.card-icon {
  flex-shrink: 0;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  display: grid;
  place-items: center;
  margin-top: 1px;
}

.icon-progress {
  background: var(--color-success-soft);
  color: var(--color-success);
}

.icon-ai {
  background: var(--color-primary-soft);
  color: var(--color-primary);
}

.icon-doc {
  background: var(--color-info-soft);
  color: var(--color-info);
}

/* 卡片内容排版 */
.card-content {
  flex: 1;
  min-width: 0;
}

.card-header-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  margin-bottom: 4px;
}

.card-title {
  font-size: 11px;
  font-weight: 700;
  color: var(--color-text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.card-badge {
  font-size: 9px;
  font-weight: 600;
  padding: 1px 5px;
  border-radius: 4px;
  line-height: 1.3;
}

.badge-success {
  background: var(--color-success-soft);
  color: var(--color-success);
}

.badge-primary {
  background: var(--color-primary-soft);
  color: var(--color-primary-hover);
}

.badge-info {
  background: var(--color-info-soft);
  color: var(--color-info);
}

.card-desc {
  margin: 0 0 4px;
  font-size: 10px;
  color: var(--color-text-muted);
  line-height: 1.35;
}

.card-progress-bar {
  width: 100%;
  height: 4px;
  background: var(--color-border);
  border-radius: 2px;
  overflow: hidden;
  margin: 4px 0;
}

.progress-fill {
  height: 100%;
  background: var(--color-success);
  border-radius: 2px;
}

.card-meta {
  display: flex;
  justify-content: space-between;
  font-size: 9px;
  color: var(--color-text-muted);
}

.card-status-line {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 9px;
  font-weight: 600;
  color: var(--color-success);
}

.status-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--color-success);
  box-shadow: none;
}

.card-quote {
  font-size: 9px;
  color: var(--color-text-secondary);
  line-height: 1.35;
  font-style: italic;
  background: var(--color-surface);
  padding: 3px 6px;
  border-radius: 4px;
  border: 1px solid var(--color-border);
}

/* 响应式调整 */
@media (max-width: 1100px) {
  .card-progress {
    width: 196px;
    left: 0;
    padding: 8px 11px;
  }
  .card-ai-plan {
    width: 204px;
    right: 0;
    padding: 8px 11px;
  }
  .card-knowledge {
    width: 208px;
    right: 0;
    padding: 8px 11px;
  }
}
</style>
