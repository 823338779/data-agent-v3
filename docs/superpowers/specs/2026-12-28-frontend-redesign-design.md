# Frontend UI & Interaction Redesign Design

## 1. Intent & Why

The current `frontend/` implementation is a functional React 19 + Vite workbench styled with a single 421-line custom CSS file (`src/styles.css`) in a warm paper/terracotta palette. While the business workflows (streaming ReAct chat, reasoning & tool-call traces, ODS data source binding, Git repository & workflow review, Knowledge Base with Feishu sync, and sandbox file downloads) are complete, the interface suffers from clear visual and ergonomic issues:

- **Lack of design cohesion**: Controls, spacing, typography, and feedback messages do not follow a unified design system.
- **Cramped, cluttered layouts**: Account Settings (`RepositorySettings` + `OdsSourceSettings`) stacks three unrelated configuration domains (Git repository, metrics platform token, and ODS data sources) vertically inside one narrow 580px modal with poor visual separation.
- **Poorly proportioned buttons**: Primary submit actions are rendered as heavy, full-width solid brown blocks that sit almost flush against the next form label; secondary/inline actions are bare text buttons with weak visual boundaries and inconsistent hit areas.

This redesign establishes a crisp, modern minimalist tool aesthetic inspired by **Linear, Notion, and Vercel** (light mode only), backed by **Tailwind CSS v4 + Lucide Icons + Radix UI headless primitives**, while preserving 100% of existing business logic, API contracts, SSE streaming behavior, and accessibility.

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals
- Establish a unified **modern minimalist light-mode design system** (neutral zinc/gray scale, crisp 1px borders, subtle shadows, clear typographic hierarchy, semantic status badges, and structured alert banners).
- Fix button hierarchy and proportions across the entire app with a strict 4-variant (`primary`, `secondary`, `ghost`, `danger`) and 4-size (`sm`, `md`, `lg`, `icon`) `Button` primitive.
- Redesign **Account Settings** into a wide 2-column tabbed modal (`Git 仓库` / `指标平台` / `ODS 数据源`) so each domain has dedicated breathing room and clear form-action separation.
- Redesign **Knowledge Base Manager** into a spacious, hairline-divided 3-column modal workspace with segmented Edit/Preview controls and clear index status pills.
- Elevate the **Chat Workbench** (sidebar, topbar, welcome screen, streaming message layout, reasoning/tool traces, composer & ODS popover, workflow review / `ask_user` actions, sandbox file cards) and **Login/Register** screen to the same visual standard.
- Keep all existing tests passing (updating DOM/dialog assertions where Radix primitives replace native `<dialog>`).

### Non-Goals
- **No dark mode or theme switcher** (explicitly excluded by user).
- **No backend or API changes** (all endpoints, payloads, optimistic locking, and SSE event formats remain unchanged).
- **No new business features** or router overhaul (keep existing `/chat/:id` URL synchronization).
- **No replacement of Markdown rendering** (`react-markdown` + `remark-gfm` and iframe `srcdoc` preview stay intact).

### Anti-Goals
- **No full-width giant submit buttons inside settings forms** or buttons touching adjacent labels.
- **No raw unstyled `<p>` status/error messages** floating loose in forms; use structured `AlertBanner` components with appropriate ARIA roles (`status` / `alert`).
- **No loss of keyboard accessibility or IME safety**: Escape-to-close dialogs/popovers, focus management, and CJK IME `isComposing` Enter-key handling must remain intact.
- **No visual bloat**: Avoid heavy gradients, decorative illustrations, or low-contrast gray-on-gray text.

---

## 3. Technical Approach

### Approaches Considered
1. **Approach A — Pure Modular CSS Design System (Zero New Dependencies)**: Split `styles.css` into tokens/components/pages CSS and build lightweight React wrappers without adding npm dependencies. Lower migration churn, but requires hand-rolling modal focus traps, popovers, and custom SVG icons.
2. **Approach B — Tailwind CSS v4 + Lucide Icons + Radix UI Headless Primitives (Selected)**:
   - Install `tailwindcss`, `@tailwindcss/vite`, `lucide-react`, `@radix-ui/react-dialog`, `@radix-ui/react-popover`, and `clsx` + `tailwind-merge` (for a clean `cn()` helper).
   - Build a small set of reusable UI primitives under `src/components/ui/` (shadcn-style local components owned by the repo, no heavy external component framework).
   - Replace custom `<dialog>` and hand-rolled popover/icon boilerplate with accessible Radix primitives and crisp Lucide icons.
   - Trade-off: Adds npm dependencies and requires updating Vite config and tests that previously mocked `HTMLDialogElement.prototype.showModal`, in exchange for faster iteration, consistent spacing/tokens, standard icon craft, and rock-solid dialog/popover accessibility.

User selected **Approach B**.

---

## 4. Constraints

- **Existing Toolchain**: React 19.3.1, Vite 8.4.1, TypeScript 7.0.2, Vitest 5.1.2 (`jsdom`), `@testing-library/react` 16.3.3.
- **CSP in `frontend/index.html`**: Preserve `<meta http-equiv="Content-Security-Policy" content="frame-src 'none'" />`. Update `<meta name="theme-color" content="#ffffff" />`.
- **Single-responsibility component structure**: Keep UI primitives cleanly separated in `src/components/ui/`, preserving existing domain modules (`api.ts`, `odsApi.ts`, `history.ts`, `stream.ts`, `conversation.ts`, `config.ts`, `types.ts`) untouched.
- **Test Compatibility**: Existing unit tests (`conversation.test.ts`, `history.test.ts`, `stream.test.ts`) must pass untouched; component tests (`App.*.test.tsx`, `KnowledgeBaseManager.test.tsx`, `OdsSourceSettings.test.tsx`, `SandboxFiles.test.tsx`) must preserve all behavioral coverage and be updated only where Radix Dialog/Popover or tabbed Settings navigation changes how elements are queried or opened.

---

## 5. Design System Specification (Light Mode Only)

### 5.1 Color Tokens
- **Surfaces**:
  - Primary canvas / modals / cards: `#FFFFFF` (`bg-white`)
  - Sidebar / secondary rail / subtle header tint: `#F7F7F8` (`bg-zinc-50`)
  - Hover / subtle interactive fill: `#F4F4F5` (`bg-zinc-100`)
  - Active selection fill (sidebar / tabs): `#FFFFFF` with `border-zinc-200/80 shadow-2xs` (on `zinc-50` rail) or `bg-zinc-100` (on white surface)
- **Ink (Text)**:
  - Primary: `#18181B` (`text-zinc-900`)
  - Secondary: `#52525B` (`text-zinc-600`)
  - Muted / help / metadata: `#71717A` (`text-zinc-500`)
- **Borders**:
  - Default hairline: `#E4E4E7` (`border-zinc-200`)
  - Subtle divider: `#F4F4F5` (`border-zinc-100`)
  - Strong / hover: `#D4D4D8` (`border-zinc-300`)
- **Primary Action**:
  - Solid primary: `#18181B` (`bg-zinc-900 text-white hover:bg-zinc-800`)
  - Focus ring: `focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900/15 focus-visible:border-zinc-400`
- **Semantic States**:
  - Success / Connected / Indexed: `bg-emerald-50 text-emerald-700 border-emerald-200` (dot: `bg-emerald-500`)
  - Warning / Pending / Unconfigured: `bg-amber-50 text-amber-700 border-amber-200` (dot: `bg-amber-500`)
  - Danger / Error / Failed: `bg-red-50 text-red-700 border-red-200` (solid confirm: `bg-red-600 text-white hover:bg-red-700`)

### 5.2 Typography
- Sans: `Inter, -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif`
- Mono: `"JetBrains Mono", ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace` with `tabular-nums` for durations, ports, byte sizes, and character counts.
- Scale: Page/Modal titles `18px–20px font-semibold tracking-tight`; Section headings `14px–15px font-semibold`; Body/Chat `14px–15px leading-relaxed`; Labels `13px font-medium`; Help/Meta `12px text-zinc-500`.

### 5.3 Button System (`src/components/ui/Button.tsx`)
- **Variants**:
  - `primary`: `bg-zinc-900 text-white hover:bg-zinc-800 disabled:bg-zinc-200 disabled:text-zinc-400 shadow-2xs`
  - `secondary`: `bg-white text-zinc-800 border border-zinc-200 hover:bg-zinc-50 hover:border-zinc-300 disabled:opacity-50 shadow-2xs`
  - `ghost`: `bg-transparent text-zinc-600 hover:bg-zinc-100 hover:text-zinc-900 disabled:opacity-50`
  - `danger`: `bg-white text-red-600 border border-red-200 hover:bg-red-50 hover:border-red-300 disabled:opacity-50`
  - `danger-solid`: `bg-red-600 text-white hover:bg-red-700 disabled:opacity-50`
- **Sizes**:
  - `sm`: `h-8 px-2.5 text-xs rounded-lg gap-1.5`
  - `md` (default): `h-9 px-3.5 text-sm rounded-lg gap-2`
  - `lg`: `h-10 px-4 text-sm rounded-lg gap-2`
  - `icon`: `h-8 w-8 p-0 rounded-lg`
- **Placement Rule**: Inside Settings and Knowledge Base forms, submit buttons use natural width (`w-auto`, `size="md"` or `size="sm"`) inside a cleanly separated action bar (`mt-5 pt-4 border-t border-zinc-100 flex items-center justify-end gap-2`). Only Login/Register uses a full-width `size="lg"` submit button.

### 5.4 Shared UI Primitives (`src/components/ui/`)
- `Button.tsx` — Variant & size button primitive.
- `Input.tsx` & `Textarea.tsx` — Crisp `h-9` (or `h-10` on auth) white inputs with `border-zinc-200 rounded-lg`, subtle inner clarity, and consistent focus/disabled states.
- `Badge.tsx` — Pill status indicator (`neutral`, `success`, `warning`, `danger`).
- `AlertBanner.tsx` — Structured feedback box (`info`, `success`, `warning`, `error`) with Lucide icon and `role="status"` or `role="alert"`.
- `Dialog.tsx` — Thin wrapper over `@radix-ui/react-dialog` with subtle backdrop blur/dim (`bg-zinc-950/25 backdrop-blur-[1px]`), smooth enter transition, and standardized header/close button.
- `Popover.tsx` — Thin wrapper over `@radix-ui/react-popover` for the ODS source selector.

---

## 6. Page & Interaction Specifications

### 6.1 Login & Register (`AccountApp.tsx`)
- Full-viewport subtle neutral canvas (`bg-zinc-50`) centering a crisp white card (`max-w-[400px] w-full rounded-2xl border border-zinc-200 bg-white p-8 shadow-sm`).
- Top brand lockup (`AgentMark` in a `zinc-900` rounded-xl icon badge + `ReAct.` wordmark).
- Clear heading (`登录你的账号` / `创建账号`) and concise subtitle.
- Structured vertical form with clear `16px` field gaps, `12px` help text directly beneath inputs, `AlertBanner` for success/error feedback, a `size="lg"` full-width primary submit button, and a clean bottom divider + mode switch link.
- Checking / offline error states reuse the same centered card shell with a spinner icon or retry `Button`.

### 6.2 Main Chat Workbench (`App.tsx`)
- **Shell**: Full-height flex layout (`h-dvh overflow-hidden bg-white`).
- **Left Sidebar (`w-[260px] bg-zinc-50 border-r border-zinc-200 flex flex-col`)**:
  - **Brand header**: `ReAct.` brand lockup + mobile close icon button.
  - **New Conversation CTA**: Clean `secondary` full-width `h-9` button with `Plus` icon (`新建对话`).
  - **Conversation History**: Section label (`对话记录`, `11px font-medium text-zinc-400 uppercase/tracking-wider`), scrollable list of sessions. Active session uses a crisp elevated white pill (`bg-white text-zinc-900 font-medium border border-zinc-200/80 shadow-2xs`); inactive uses `text-zinc-600 hover:bg-zinc-200/50`. Streaming sessions show a subtle pulsing dot.
  - **Account Footer**: Clean top border (`border-t border-zinc-200`), compact user row (monogram avatar circle + truncated username), followed by 3 tidy `ghost` `sm` buttons with icons (`BookOpen` 知识库, `Settings` 账号设置, `LogOut` 退出登录).
  - **Mobile (`< 768px`)**: Slide-over drawer with scrim, preserving existing `inert` and Escape handling.
- **Topbar (`h-14 px-6 border-b border-zinc-100 bg-white/90 backdrop-blur flex items-center justify-between`)**:
  - Left: Mobile menu icon button + `ConversationTitle`. In display mode, shows crisp `14px font-semibold text-zinc-900` title with a subtle `ghost` `icon`/`sm` rename button (`Pencil` icon, accessible label `重命名`). In edit mode, shows a compact `h-8` input + `sm` `primary` 保存 / `ghost` 取消 buttons + inline error.
  - Right: Compact model connection pill (`Badge`-styled status with green/amber/gray dot, model name, and `已配置` tag when ready).
- **Welcome State (Empty Conversation)**:
  - Centered `max-w-xl` hero with subtle `AgentMark` emblem, crisp heading (`从一个问题开始`), short subtitle, `ConnectionNotice` card (if checking/unconfigured/offline), and a **2-column grid of prompt starter cards** (`rounded-xl border border-zinc-200 bg-white p-3.5 hover:border-zinc-300 hover:bg-zinc-50` with subtle `ArrowUpRight` icon).
- **Message Stream (`max-w-3xl mx-auto px-6 py-6`)**:
  - **User messages**: Right-aligned neutral pill (`bg-zinc-100 text-zinc-900 rounded-2xl rounded-br-sm px-4 py-2.5 text-sm leading-relaxed max-w-[85%]`).
  - **Assistant messages**: Left-aligned clean editorial flow with compact `28px` agent emblem + `Agent` label. Markdown prose styled cleanly (headings, lists, blockquotes, horizontal rules, rounded bordered tables with `bg-zinc-50` headers, code blocks with `bg-zinc-50 border border-zinc-200 rounded-xl` and refined preview/source toggle bar for `iframe` blocks).
  - **Reasoning & Tool Traces (`TraceGroup`, `ReasoningBlock`, `ToolCall`)**: Refined collapsible summary triggers with Lucide icons (`ChevronRight` rotating 90deg when open, `Loader2` spinning when active, `Wrench`, `Check`, `AlertCircle`), subtle left border guide (`border-l-2 border-zinc-200 pl-3.5`), and clean white bordered detail cards (`bg-white border border-zinc-200 rounded-xl`) with `bg-zinc-50` method header bar and monospace parameter/result panes.
  - **Sandbox Files (`SandboxFiles.tsx`)**: Compact horizontal attachment cards (`border border-zinc-200 bg-zinc-50/70 rounded-xl px-3.5 py-2.5`) showing `FileText` icon, filename, tabular file size, and a `secondary` `sm` `下载文件` button with `Download` icon.
  - **Workflow Review / `ask_user` Options**: Structured action bar beneath the assistant message (`flex flex-wrap gap-2 mt-3`). Primary workflow action (`提交当前草稿`) can be highlighted cleanly while other options render as crisp `secondary` `md` buttons with subtle right arrow.
  - **Message Actions**: Subtle `ghost` `sm` `复制` button (`Copy` / `Check` icon) below completed replies.
  - **Jump to Bottom**: Floating pill button (`rounded-full bg-white border border-zinc-200 shadow-sm text-xs`) with `ArrowDown` icon.
- **Composer (`max-w-3xl mx-auto px-6 pb-4 pt-2`)**:
  - Floating white container (`rounded-2xl border border-zinc-200 bg-white shadow-xs focus-within:border-zinc-400 focus-within:ring-2 focus-within:ring-zinc-900/5`).
  - Auto-growing borderless `<textarea>` (`text-sm leading-relaxed`), preserving CJK IME composition and Shift+Enter behavior.
  - Bottom toolbar:
    - Left: `OdsSourcePicker` built on Radix `Popover` — compact `h-8` pill trigger with `Database` icon (`未选择 ODS` in muted style, or active tinted pill showing `name / schema`). Popover menu (`w-80 rounded-xl border border-zinc-200 bg-white p-3 shadow-lg`) shows title, `去账号设置` `ghost` `sm` link (which opens Settings directly on the **ODS 数据源** tab), concise note, selectable source list with `Check` icon on selected item, cancel selection action, and clean inline "新建会话切换" confirmation box when switching a bound session.
    - Right: Concise shortcut/status hint (`text-[11px] text-zinc-400`) + `h-8 w-8 rounded-lg` `primary` send button (`ArrowUp` icon).
  - Subtle footnote below composer (`text-[11px] text-zinc-400 text-center`).

### 6.3 Account Settings Modal (`RepositorySettings.tsx` + `OdsSourceSettings.tsx`)
- Built with Radix `Dialog`: wide 2-column shell (`max-w-[780px] w-[calc(100%-2rem)] h-[min(640px,85dvh)] p-0 overflow-hidden flex flex-col md:flex-row rounded-2xl border border-zinc-200 bg-white shadow-xl`).
- **Left Sidebar Navigation (`md:w-52 shrink-0 bg-zinc-50 border-b md:border-b-0 md:border-r border-zinc-200 p-4 flex flex-col gap-1`)**:
  - Title: `账号设置` (`text-base font-semibold text-zinc-900 px-2 pb-3`).
  - 3 tab buttons (`role="tab"` inside `role="tablist"`):
    1. `Git 仓库` (`GitBranch` icon) — default tab when opened from sidebar.
    2. `指标平台` (`KeyRound` icon).
    3. `ODS 数据源` (`Database` icon) — auto-selected when opened via `OdsSourcePicker`'s `去账号设置`.
  - Active tab uses crisp white pill (`bg-white text-zinc-900 font-medium border border-zinc-200/80 shadow-2xs`); inactive uses `text-zinc-600 hover:bg-zinc-200/50`.
- **Right Content Pane (`flex-1 min-w-0 flex flex-col overflow-hidden`)**:
  - Top bar with active section title, concise subtitle, and modal close `icon` button (`X`, `aria-label="关闭账号设置"`).
  - Scrollable body (`flex-1 overflow-y-auto px-6 py-5 space-y-5`):
    - **Git 仓库 Tab**:
      - Status summary card (`rounded-xl border border-zinc-200 bg-zinc-50/60 p-4 flex items-center justify-between`) showing current repo (`config.repository ?? '尚未配置'`) and token `Badge` (`已配置` success / `尚未配置` neutral).
      - Clean form card (`rounded-xl border border-zinc-200 bg-white p-5 space-y-4`) for 仓库 and Gitea 访问令牌, with right-aligned `Button` (`保存仓库设置`) in a separated footer (`pt-4 border-t border-zinc-100 flex justify-end`).
      - Feedback via `AlertBanner` (instead of raw floating text).
      - Pending Draft Blockers section (when `blockers.length > 0`): crisp list of blocker cards with `打开会话` (`secondary` `sm`) and `放弃草稿` (`danger` `sm`) + clean inline confirmation card.
    - **指标平台 Tab**:
      - Status summary card showing platform token configured `Badge`.
      - Clean form card for 指标平台访问令牌 + right-aligned `保存平台令牌` `Button` in separated footer.
      - Feedback via `AlertBanner`.
    - **ODS 数据源 Tab (`OdsSourceSettings.tsx`)**:
      - Section header row with `添加数据源` (`primary` `sm` with `Plus` icon) when not editing.
      - Source list: clean cards (`rounded-xl border border-zinc-200 bg-white p-4 flex items-center justify-between gap-4`) showing name, `schema · host:port` metadata, and compact `编辑` (`secondary` `sm`) / `删除` (`danger` `sm`) buttons, plus inline confirmation card when deleting.
      - Add/Edit form: crisp bordered card with 2-column responsive grid (`grid-cols-1 sm:grid-cols-2 gap-4`), clean checkbox alignment for `使用空密码`, and bottom action bar (`取消` `ghost` `sm` | `测试连接` `secondary` `sm` | `保存数据源` `primary` `sm`).
      - Feedback via `AlertBanner`.

### 6.4 Knowledge Base Manager Modal (`KnowledgeBaseManager.tsx`)
- Built with Radix `Dialog`: spacious modal (`max-w-[1160px] w-[calc(100%-2rem)] h-[min(780px,88dvh)] p-0 overflow-hidden flex flex-col rounded-2xl border border-zinc-200 bg-white shadow-xl`).
- **Header (`h-14 px-5 border-b border-zinc-200 flex items-center justify-between shrink-0`)**: Title (`知识库管理`), subtle subtitle, and close `icon` button (`aria-label="关闭知识库管理"`).
- **Feedback bar**: When global error/message exists, show a slim `AlertBanner` cleanly below the header.
- **3-Column Split Body (`flex-1 min-h-0 grid grid-cols-1 lg:grid-cols-[240px_260px_minmax(0,1fr)] divide-y lg:divide-y-0 lg:divide-x divide-zinc-200`)**:
  - **Column 1 — 知识库 (`bg-zinc-50/50 flex flex-col min-h-0`)**: Sticky subheader with title + `新建知识库` `secondary` `sm` button; inline create/edit form card when active; scrollable KB list with active elevated white pill + doc count badge; compact bottom footer (`编辑名称` `ghost` `sm`, `删除知识库` `danger` `sm`).
  - **Column 2 — 文档列表 (`bg-white flex flex-col min-h-0`)**: Subheader with title + compact `新建文档` / `绑定飞书` `sm` buttons; scrollable document list showing title and semantic index `Badge` (`已索引` emerald / `索引中` amber / `索引失败` red).
  - **Column 3 — 文档工作区 (`bg-white flex flex-col min-h-0 p-5 overflow-y-auto`)**:
    - For Markdown documents: clean title input, segmented `编辑` / `预览` pill toggle (`bg-zinc-100 p-0.5 rounded-lg`), index status badge, full-flex monospace `<textarea>` or Markdown preview surface, and a clean bottom action bar (`保存文档` `primary`, `删除文档` `danger`).
    - For Feishu bound documents: clean metadata card (source badge, link, last sync info, index status badge, explanatory note box) + action bar (`同步文档` `primary`, `删除文档` `danger`).
    - For empty states: centered subtle icon + concise guidance text.

---

## 7. Left to the Builder

- Exact Tailwind v4 configuration details (`@tailwindcss/vite` plugin wiring in `vite.config.ts`, `@import "tailwindcss";` and `@theme` / prose typography rules in `src/index.css`).
- Exact animation durations/easings for dialog/popover transitions (keep subtle, ≤150ms, respecting `prefers-reduced-motion`).
- Fine-grained responsive adjustments below `768px` (e.g. stacking the Settings tab bar horizontally on mobile).
- Updating Vitest component tests to work cleanly with Radix Dialog/Popover portals and the new tabbed Settings navigation while keeping 100% of behavioral assertions intact.
