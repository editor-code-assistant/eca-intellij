# Changelog

## [Unreleased]

## 0.38.0

- `/resume` opens the resume picker, also mid-turn, and `latest` resumes the last chat; it tells prompts, agent, model and flags, open chats left out (bump `eca-webview`).

## 0.37.1

- Updating the server no longer deletes the binary other projects' servers run, losing file access on macOS: each version gets its own directory, removed once unused.

## 0.37.0

- Copy answers and code, error cards for failed turns, web sources under answers, named flags, keyboard-reachable buttons and screen-reader notices (bump `eca-webview`).

## 0.36.1

- Show the image the agent looked at with `view_image` right after its tool call, compact, to expand and zoom, like eca-emacs (bump `eca-webview`).

## 0.36.0

- Dictate prompts with the mic next to Send: the plugin records the microphone and the chat model's provider transcribes it, on servers supporting it (bump `eca-webview`).

## 0.35.2

- Show the speed of each turn under its answer, e.g. `412 output tokens · 87 tok/s`, out of the subheader once it ended, on servers supporting it (bump `eca-webview`).

## 0.35.1

- Show what each turn used under its answer, e.g. `claude-sonnet-4-5 · 9.8s · 412 output tokens · $0.03`, also in reopened chats, on servers supporting it (bump `eca-webview`).

## 0.35.0

- Roll the chat back to a flag from its line: the flag stays and only what came after it goes, on servers supporting it (bump `eca-webview`).
- Show why a provider login failed on its card instead of a Login button spinning until it times out (bump `eca-webview`).

## 0.34.1

- Fix chat rollback ignoring the chosen type: it always rolled back both the messages and the tool call changes, reverting files when only the messages were picked.

## 0.34.0

- Show the progress running tool calls report, e.g. MCP progress notifications: `3/10 · Indexing files` in the chat (bump `eca-webview`) and in the inline chat status.

## 0.33.0

- Show the output tokens per second of the last model response next to the chat usage, e.g. `87 tok/s` (bump `eca-webview`).

## 0.32.1

- Bump `eca-webview`: markdown lists in chat now show bullets and indentation instead of reading as plain lines of text.

## 0.32.0

- Show subscription quota instead of costs in chat usage and provider settings (bump `eca-webview`), the default usage string format now includes `{quota}`.

## 0.31.4

- Fix high CPU while a long tool call streams (e.g. writing a big file): streamed chat content is now batched before reaching the webview.
- Bump `eca-webview`: streaming tool call args render as plain text, interrupted tool calls no longer spin forever, questions answered by another client are cleared.

## 0.31.3

- Fix chat panel freezing (Enter and clicks ignored) while waiting on the server, most visibly `/login anthropic` hanging for 5 minutes: webview messages no longer block the JCEF thread and a pending `chat/askQuestion` no longer stalls other server messages.

## 0.31.2

- Bump `eca-webview`: show the model and variant a subagent is running with in the `spawn_agent` card.

## 0.31.1

- Bump `eca-webview`: expanded thinking/tool call blocks stay open when they finish; restoring a `/command` from prompt history no longer opens the completion popup.

## 0.31.0

- Add inline chat: ask ECA from any editor via `chat/inlinePrompt`, answer streams into an inlay at the cursor with markdown rendering; click it for follow-up, stop, tool approvals.
- Fix chat deletion from other clients not removing the webview tab (`chat/deleted` forwarded a nil id).

## 0.30.0

- Bump `eca-webview`: closing a chat tab no longer deletes the chat from the server; it stays resumable until retention cleanup or `/delete-chat` removes it.

## 0.29.0

- Support `editor/getDefinition` and `editor/getReferences` server requests backed by IntelliJ PSI.

## 0.28.7

- Bump `eca-webview`: pasted images show as thumbnail chips in the prompt and are detached after sending.

## 0.28.6

- Bump `eca-webview`: keep unsent prompt text when switching to MCP/settings views and back.

## 0.28.5

- Fix plugin load failure on 2026.2+ (`ClassNotFoundException: com.intellij.ui.jcef.JBCefBrowser`): declare optional dependency on the new `com.intellij.modules.jcef` plugin.
- Fix server download failing during eca release windows: resolve the latest version from the published GitHub release instead of master's `ECA_VERSION`, and fall back to the previously downloaded binary when the download fails.

## 0.28.4

- Bump `eca-webview`: typeahead search in select box dropdowns, typing jumps to the next option matching the typed prefix in agent/model/variant lists.

## 0.28.3

- Bump `eca-webview`: fix Stop button unresponsive during fast streaming by memoizing markdown rendering; fix per-chat model selection resetting to session default.

## 0.28.2

- Bump `eca-webview`: chat UI fixes (duplicate flags, Thinking stuck after stop, animation overshoot, rollback flicker, message actions) and steering message remove/edit.

## 0.28.1

- Bump `eca-webview`: fix Windows path display (relative labels, basenames, non-ASCII decoding) and CRLF diffs in tool calls.

## 0.28.0

- Bump `eca-webview`: show shell command breakdown with remember state in tool call approvals; Accept and remember lists the command keys it would newly save.

## 0.27.4

- Fix server download and lifecycle: verify sha256, install atomically, timeout initialize, allow stop/restart of stuck servers, re-download after macOS SIGKILL.
- Bump `eca-webview`: show a distinct stopped server state instead of the Starting label.

## 0.27.3

- Bump `eca-webview`: add a chat context-usage bar broken down by category, with a swatch legend on hover and click to run /context.

## 0.27.2

- Bump `eca-webview`: keep the clicked collapsible header pinned to its on-click position during the open/close animation so users can read the block from its start.

## 0.27.1

- Bump `eca-webview`: make the chat-resume picker readable on Light LAFs, and fix a TypeError when `chat/selectChat` arrives before the chat slot exists in the webview.

## 0.27.0

- Forward `chat/list` and `chat/open` requests to the eca server so the embedded webview's resume-chat picker can list and open persisted chats.

## 0.26.16

- Bump `eca-webview`: color the chat-subheader MCP `requires-auth` count in yellow (matching `starting`) so servers awaiting authentication are visible at a glance.

## 0.26.15

- Fix intermittent stale paint when switching Settings tabs (#21) where the previous tab body stayed visible behind the new one. The `JBCefBrowser` was built with `setOffScreenRendering true`; CEF's OSR pipeline occasionally failed to invalidate the freed region when a large React subtree (e.g. `LogsTab`'s up-to-5000-entry buffer) was unmounted and a sibling mounted in the same commit, leaving prior pixels onscreen until the next paint event. Switched to heavyweight rendering.

## 0.26.14

- Fix empty Settings → MCPs tab on tool-window reopen (#22). `webview/ready` now replays the cached MCP roster as `tool/serversUpdated`, and `on-initialized` merges into `:session` instead of clobbering it (notifications that race ahead of `initialized` no longer get wiped).
- Bump `eca-webview`: shrink the welcome-message logo and left-align the welcome text block, while keeping the logo and any markdown heading centered.

## 0.26.13

- Wire `mcp/addServer`, `mcp/removeServer` and `tool/serverRemoved` end-to-end so the inline "+ Add MCP server" form and per-row remove button on the Settings → MCPs tab work in IntelliJ. The two requests are dispatched on a future to keep the JS-query thread responsive; the inbound `tool/serverRemoved` notification dissocs the server from the per-project session map and re-broadcasts the full roster as `tool/serversUpdated` so any consumer that only listens to the full-list message still converges.
- Soften chat success-green on Light LAFs (MCP running indicator, approve button, MCP-resource icon). `JBColor/GREEN` is `#00FF00` on Light; now uses `#3C9F40` (Light) / `#629655` (Dark).
- Bump `eca-webview`: switch chat/settings hover backgrounds to opacity-only across 16 SCSS files. `var(--eca-base-hover)` was wired to `Borders.ContrastBorderColor`, which is dark on Light LAFs and produced a black block on hover.
- Bump `eca-webview`: paint the select-box dropdown with `--eca-panel-bg` instead of `--eca-tooltip-bg`. IntelliJ New UI keeps `ToolTip.background` dark even on Light, which made the agent/variant/model popup unreadable on light themes. Option hover uses a `color-mix` overlay.

## 0.26.12

- Fix `clean publishPlugin` failing on a fresh CI runner with clojurephant 0.8.0: `clojure.builds.named("main")` was passing `runtimeClasspath.asPath + "build/classes/kotlin/main"` (a single concatenated string with no separator) to `classpath.from(...)`, which the stricter input validation rejected as an unstat-able path. Now passes a proper `FileCollection` (`runtimeClasspath + file("build/classes/kotlin/main")`), mirroring the working `clojureRepl` block.

## 0.26.11

- Fix `publish_plugin` CI: checkout the `eca-webview` git submodule so `bb publish-plugin` can build the webview (previous run failed on `ENOENT eca-webview/package.json`).

## 0.26.10

- Add GitHub Actions workflow that publishes the plugin to the JetBrains marketplace and creates a GitHub Release with the built zip on every `X.Y.Z*` tag push, so users can install the latest version without waiting for JetBrains review.

## 0.26.9

- Add `bb build-prod-plugin` / `bb install-prod-plugin` tasks for producing/installing a prod-flavored plugin zip locally (builds the webview production assets and runs `./gradlew clean buildPlugin -PprodBuild`, which skips bundling `src/main/dev-resources/is-dev` so the plugin loads `http://eca/index.html` instead of the Vite dev server). Use these when you want to dogfood prod behavior without keeping `bb dev-webview` running.
- Fix blank ECA tool window: the bundled React webview was crashing during init on `crypto.randomUUID` (a Chromium "secure context"-only API) because it loads from `http://eca/...`, leaving the panel empty with nothing logged in `idea.log`. `webview/index.html` now ships an inline polyfill (built on the still-available `crypto.getRandomValues`) that runs before the deferred React module evaluates. Same release also includes related JCEF hardening — per-`JBCefClient` JSQuery pool size, earlier `onLoadStart` bridge injection, `JBCefApp.isSupported` Swing fallback, multi-project `Reload ECA webview`/`Open ECA webview devtools` action fix — diagnostics (CEF load-error notifications + idea.log entries, 10s `webview/ready` watchdog, structured server-status broadcast logging), suppression of the spurious `ERR_ABORTED` notification from the Reload action's own two-step `loadURL`, and a correct favicon path (was 500-ing on `/logo.png`).

## 0.26.8

- Add `_selected` SVG variants for the ECA tool-window stripe icon (`eca_light_selected.svg`, `eca_dark_selected.svg`). IntelliJ now swaps in the white logo when the ECA tool-window button is in the selected/highlighted state, so the icon stays legible on top of the IDE's blue selection background instead of the teal-on-blue blend reported in #17.
- Translate the standard Emacs caret-motion chords `Ctrl-A`/`Ctrl-E`/`Ctrl-P`/`Ctrl-N`/`Ctrl-F`/`Ctrl-B` inside the ECA chat prompt into `Home`/`End`/`Up`/`Down`/`Right`/`Left` via a CEF keyboard handler attached to the JCEF webview, so the IntelliJ Emacs keymap finally works in the prompt as it does everywhere else in the IDE. The chord is only consumed when the active IntelliJ keymap name contains `emacs`, the focused element is editable, and no `Shift`/`Alt`/`Meta` is held — so users on the default keymap keep Chromium's native `Ctrl-A` (select-all) and `Ctrl-F` (find) inside the webview. Closes #16.

## 0.26.7

- Forward the optional `chatId` field from the webview to the server on `chat/selectedModelChanged` and `chat/selectedAgentChanged` notifications, so per-chat model/agent selection is scoped correctly. Strip `chatId` from the persisted `:server-config` snapshot when re-broadcasting `config/updated` to the webview, so a stale per-chat scope never leaks on `webview/ready` replay. Mirrors eca-emacs#231.

## 0.26.6

- Bump `eca-webview`: trim the chunky top/side padding that appeared inside every popover in the IntelliJ tool window (commands picker, file mentions, select dropdowns, contexts list). The padding came from `react-tooltip`'s internal `.react-tooltip-content-wrapper` shipping `padding: 8px 16px` baked into the library CSS, which stacked on top of the outer `.eca-tooltip` padding (and on top of every per-popup `padding: 0 !important` override). It is now zeroed in `ToolTip.scss` so each tooltip/popup controls its own padding via the outer element only.
- Bump `eca-webview`: prevent a crash in the chat command picker (`/`) when a `ChatCommand.arguments` field arrives as `null` from the server.

## 0.26.5

- Bump `eca-webview`: drop the 0.3em bottom margin on the chat prompt-area inside the IntelliJ tool window. The tool window already supplies framing, so the margin read as wasted vertical space between the prompt and the panel's bottom edge. (Same change also applies to `eca-vscode` and `eca-web`; the modal-card margins around the centered prompt in `eca-desktop` are kept.)
- Bump `eca-webview`: restore the empty-chat centered-welcome layout in `eca-desktop` / `eca-web`. A recent `.messages-wrapper` insertion (added so the floating scroll-to-latest button could share a positioning ancestor with the scroller) silently broke two `>` direct-child selectors in the `.hero-mode` block of `Chat.scss`, leaving the welcome stranded at the center of the messages region and the prompt pinned at the very bottom of the viewport. Walking through the wrapper restores welcome+prompt as a centered group with empty space top and bottom. No visible change in IntelliJ since hero mode never triggers there (`isWeb` is false for `data-editor="intellij"`); included in this bump because the fixes ship together upstream.

## 0.26.4

- Bump `eca-webview`: restore chat vertical scroll. A recent `.message-row { overflow: hidden }` rule (intended to clip wide content like syntax-highlighted code) was triggering CSS Flexbox §4.5 behavior that collapsed each row's automatic min-height to 0, letting messages be flex-shrunk and visually cropped instead of overflowing into the chat scroller. The fix locks each row's height to its content (`flex-shrink: 0`) so vertical overflow propagates to the messages scroller as intended.

## 0.26.3

- Bump `eca-webview`: chat prompt area now renders flat (no border, no rounded corners, no drop-shadow) inside the IntelliJ tool window. The modal-card treatment recently added for `eca-desktop`'s wide window looked out of place in narrow side panels, so it's now scoped to `eca-desktop` only.
- Bump `eca-webview`: keep the compact wide-width spacing for the right-side subheader actions (trust toggle, timeline, export, clear, settings) when the IntelliJ tool window is dragged narrow. The previous mobile breakpoint was inflating each icon to a 44×44 hit-target box and introducing uneven gaps between them; the rule is now scoped to actual touch devices only.

## 0.26.2

- Hide the JCEF webview "Open DevTools" right-click entry in production builds (now gated by `config/dev?`); the toolbar DevTools button remains dev-only as before.
- Fix broken tool-window `icon` reference in `plugin.xml` that pointed to a non-existent class; now points to `dev.eca.eca_intellij.Icons.ECA_LIGHT`.
- Inject missing IntelliJ theme tokens (tooltip, accent, success/warning/error, confirm-action, toggle, context, diff) so the chat UI follows the IDE's light theme. Closes #14.
- Bump `eca-webview`: chat sub-header buttons now show hover tooltips in JCEF (native HTML `title=` is suppressed by the embedded browser); `<ToolTip>` popovers (MCPs, MCP-settings tool descriptions, usage details, etc.) now follow the IDE theme on light themes; trust toggle uses flame for ON and shield-with-check for OFF to match `eca-emacs`; pulls in upstream iOS/mobile UX improvements.

## 0.26.1

- Fix Windows server binary being saved without `.exe` extension, which prevented the auto-downloaded server from launching without a manual rename workaround.
- Sync the chat trust indicator from the server on chat resume by bumping `eca-webview` to honor `selectTrust` on `config/updated` (eca #426).

## 0.26.0

- Add Settings → Global Config tab with inline JSONC editor (validates + writes atomically).
- Add Settings → Logs tab streaming live server stderr and lifecycle events.
- Settings tab-bar now scrolls horizontally inside itself instead of widening the whole webview on narrow tool-window widths.
- Global Config JSON editor uses a VS Code-style highlight palette for better readability across light and dark themes.

## 0.25.16

## 0.25.15

- Add chat/askQuestion support for inline questions.

## 0.25.14

- Trust mode can now be toggled via chat/update and applies immediately to the next tool call without requiring a new prompt.

## 0.25.13

## 0.25.12

- Add background jobs support (jobs/updated notification, jobs panel in settings, inline status icons, output viewer).

## 0.25.11

- Add chat flag support with fork and remove actions.

## 0.25.10

- Add steer prompt support for redirecting running prompts at the next LLM turn boundary.

## 0.25.9

## 0.25.8

## 0.25.8

- Add Settings page with MCPs, Providers, and Global Config tabs.

## 0.25.7

- Add MCP server disable/enable from details page.

## 0.25.6

## 0.25.5

- Fix mobile approval UI showing in editor panels.

## 0.25.4

## 0.25.3

- Sync chat deletions

## 0.25.2

- Improve rendering of user messages and codeblocks.

## 0.25.1

- Fix UI for light themes.

## 0.25.0

- UI Overhaul

## 0.24.0

- Support update mcps via mcp page.

## 0.23.0

- Support connect/logout mcp servers.

## 0.22.0

- Support eca__task UI.

## 0.21.0

- Support editor/getDiagnostics from server.
- Support querying files via # in prompt.
- Support prompt queueing.
- Support export chat to markdown file.
- Support prompt history
- Support image copy paste
- Support chat rename
- Support chat timeline navigation.

## 0.20.0

- Support for model variants.

## 0.19.2

- Minor light theme improvements

## 0.19.1

- Fix for when no models are available, allowing login.

## 0.19.0

- Add support for subagents.

## 0.18.1

- Improve usage UI.

## 0.18.0

- Rename behavior -> agent matching server.

## 0.17.3

- Fix scroll on models selection

## 0.17.2

- open markdown links in browser.

## 0.17.1

- Fix diffs crashing for new files.

## 0.17.0

- Support rollback messages in chat

## 0.16.1

## 0.16.0

- Support command to add context to system prompt.

## 0.15.1

- Bump wevbiew adding shortcut to tool call approval.
- Avoid sending multiple prompts while one is loading.

## 0.15.0

- Bump webview supporting json outputs

## 0.14.2

- Improve icon for dark themes.

## 0.14.1

- Fix @cursor context correct tracking position/file.

## 0.14.0

- Support hooks in chat.

## 0.13.0

- Support opening global config file from chat window.

## 0.12.0

- Support Accept and remember on tool call.

## 0.11.2

- Improve user shel env to spawn a interactive shell to get env.

## 0.11.1

- Improve logging for env used in eca process.

## 0.11.0

- Improve @cursor context ui.

## 0.10.1

- Avoid exceptions when checking logs.

## 0.10.0

- Support prompts args input.

## 0.9.0

- Remove deprecated repoMap as defaultContext.

## 0.8.2

- Add Intellij client-info to server initialize.

## 0.8.1

- Support increase/decrease font size. #2

## 0.8.0

- Support chat title.

## 0.7.5

- Improve ECA to use user shell for getting envs.

## 0.7.4

- Improve chat commands completion.

## 0.7.3

- Fix exceptions when focusing outside chat.

## 0.7.2

- Improve welcome message.

## 0.7.1

- Minor theme improvements.

## 0.7.0

- Support @cursor context.

## 0.6.3

- Support empty reason blocks in UI.

## 0.6.2

- Improve markdown code in chat.

## 0.6.1

- Improve theme colors.

## 0.6.0

- Support time on reason and tool call blocks.

## 0.5.5

- Bump webview: support toolCallRunning content.

## 0.5.4

- Improve tool call block header.

## 0.5.3

- Improve chat performance of long tool calls and reason freezing editor.

## 0.5.2

- Fix group id for eca actions

## 0.5.1

- Bump eca-webview.

## 0.5.0

- Add support for stderr logs access.
- Improve debugging MCP servers failed.

## 0.4.2

- Bump `eca-webview`.

## 0.4.1

- Fix regression.

## 0.4.0

- Support `config/updated` from server.

## 0.3.0

- Support usage string format in settings.

## 0.2.3

- Fix docs open in chat.

## 0.2.2

- Fix corner case where server starts but webview is not notified.

## 0.2.1

- Update plugin logos.

## 0.2.0

- Add support for tabs in chats.

## 0.1.4

- Improve color theme for light editors.

## 0.1.3

- Fix corner case where webview sends message even if js is not ready.

## 0.1.2

- Bump webview: improving prompt select-boxes.

## 0.1.1

- Fix change of selected model/behavior

## 0.1.0

- Refresh files when tool called

## 0.0.3

- Support file focus integration

## 0.0.2

## 0.0.1

- First release
