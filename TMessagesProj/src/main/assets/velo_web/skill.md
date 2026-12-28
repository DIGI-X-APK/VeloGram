---
name: velogram-mcp
description: Complete usage guide for every VeloGram MCP tool (main app + VeloGram 2-6 clones).
---

# VeloGram MCP Skill (complete, unrestricted)

VeloGram is a Telegram Android client on the user's phone; this MCP server (default `http://<phone-ip>:9010/mcp` or `http://velogram.local:9010/mcp`, Bearer token from the Web panel) controls its real accounts through the app. All results are JSON with `ok: true` or `ok: false`; errors include `error` and usually `code`, `flood_wait_seconds`, etc.

## General usage

- Start with `velo_status` then `list_accounts`.
- Pass the exact `account` string from `list_accounts` to calls: `main:<slot>` for the main app and `c2:<slot>`..`c6:<slot>` for clones. A bare integer means a main-app slot. `account` is stateless per call and does not change the phone's selected account; omit it to use the selected account of the target app.
- `list_accounts` filters: `used_only=true`, `group=used`, `group=<ISO>` (e.g. `FR`, non-used accounts of that country), `group=unknown`. Result includes `groups[]` and `apps[]` reachability.
- Clone accounts are transparently forwarded through the hub; a closed clone shows `reachable=false`.
- Chat target: `chat` accepts numeric dialog id, `@username`, or `saved`; some tools also accept `chat_id` (integer). Dialog ids: users/bots positive, basic groups negative, channels/supergroups negative, Saved Messages `saved`. Bot-API `-100...` and telegram-tt ids are normalized. Use `chat_info`, `search_peers`, `search_chats`, or `list_chats` to resolve ids. Never rely on an implicit "current chat" except for `get_current_chat` inspection.
- Channel direct messages (monoforum): `direct=true` on `read_messages`, `send_message`, `send_photo/send_file/send_media`, `forward_messages`, `send_sticker/send_gif`, `get_allowed_reactions`, `react`, `open_chat`, `take_screenshot`; `sender` selects/replies to one sender thread (managers only).
- Pagination: use returned cursor/offset/oldest id/next_offset_id fields; stop when `has_more=false`.
- Many tools require explicit `confirm=true` in the schema (delete/leave/logout/block/report/folder edit/login start). Paid-star actions require `allow_paid_stars=true` where listed.
- Media/screenshot tools return content only to the MCP caller, never send to a chat.

## 1. Status and accounts

- `velo_status` — server status/version/readiness; optional `account` to inspect one account. Start here.
- `list_accounts` — merged list of main + clone accounts: `app`, `account`, `slot`, `phone`, `name`, `username`, `current`, `used`, `country`, `country_iso`, `country_code`, `flag`, `group`; optional `used_only`, `group`.
- `current_account` — currently selected account on the phone (index, phone, name, id).
- `switch_account` — select another account on the phone; pass `account` or `phone` (digits, country code, no `+`/spaces). Clone accounts switch that clone's selected account. Verified.
- `get_me` — current account's own profile; optional `account`.
- `set_profile` — update `first_name`, `last_name`, `bio`, `username`, `photo_path`, `photo_file_name`; optional `account`.

## 2. Add account / login flow

- `login_start` — start Add Account for explicit `phone` (country code + digits; `+`/spaces allowed) + `confirm=true`; optional `first_name`, `last_name`, `switch_to_account` (default false). Returns `state=awaiting_code` with `code_type`, `code_length`, `code_delivery`, `resend_timeout_seconds`; sometimes `state=done` directly; already logged-in number returns `code=already_logged_in`. Flow expires after 10 minutes.
- `login_code` — submit `code` from the user for the active flow. Outcomes: `state=done` (verified account), `awaiting_password` (with `password_hint`), `awaiting_signup`, or structured error (`phone_code_invalid`, `phone_code_expired`, `flood_wait`).
- `login_password` — when `awaiting_password`, submit two-step `password`.
- `login_signup` — when `awaiting_signup` for a brand-new number, submit `first_name`, optional `last_name`, and `accept_terms=true` if terms popup shown. Returns `state=done` or name errors.
- `login_resend` — request a new code while `awaiting_code`; respect `resend_timeout_seconds`. Returns new code info; old code may stop working.
- `login_status` — read-only current flow state (`idle|awaiting_code|awaiting_password|awaiting_signup`), phone, reserved slot, `expires_in_seconds`, delivery/hint, logged-in accounts, selected account, last result.
- `login_cancel` — abort active flow and cancel the code with Telegram; safe when idle (`cancelled=false`).
- `logout_account` — log out one account with Telegram's real logout; requires explicit `account` or `phone` AND `confirm=true`. Verified with `logged_out=true`; selected account restored if another was selected. One account per call.

## 3. Chats, info, members

- `list_chats` — dialogs newest first: `id`, `title`, `type` (`user/bot/group/supergroup/channel/monoforum`), unread counts, pinned, `folder_id`, `last_message_date`. Options: `limit` (default 30, max 100), `folder_id` (0=all), `unread_only`, `offset`, `account`.
- `get_current_chat` — chat currently open (or last opened on phone): id, title, type.
- `get_dialogs_page` — server dialog page for advanced pagination: `limit`, `offset_date`, `offset_id`, `offset_peer`, `folder_id`, `archived`, `account`.
- `chat_info` — full info for user/bot/group/channel (names, usernames, bio/about, birthday/age, personal channel, linked discussion group, phone if visible, premium/verified/scam/fake, bot info, member count, description, monoforum availability/price). Works for public unjoined chats. Requires `chat`.
- `get_members` — members of group/supergroup/channel: `user_id`, `name`, `username`, `role`, bot/premium/verified flags. `chat` required; `filter`=`admins` (default)|`recent`|`bots`|`search`; `query` for search; `limit` (default 100, max 200); `offset`.
- `join_chat` — join a public group/channel/bot by `chat` (`@username` or link accepted).
- `start_bot` — start a bot by `username`, optional `start_param`.
- `get_peer` — resolve/inspect a peer by `chat` or `chat_id`.
- `search_peers` — search people/chats by name/username across own dialogs and global Telegram; results include dialog id and joined flag. Requires `query`.
- `search_chats` — search own dialogs only; requires `query`.
- `global_search` — search public Telegram only; `query` required; optional `limit`, `broadcasts`, `bots`.

## 4. Reading messages and history

- `read_messages` — newest-first messages of one chat: `chat` required; `limit` (default 20, max 100); `before_id` = oldest_id of previous page for older; each message has id, sender, text, date, media kind, reply_to+snippet, inline buttons, hyperlink entities, reactions, views/forwards for channel posts. Options `direct`, `sender`. Works for public unjoined channels. Repeat until `has_more=false`.
- `read_history` — paginated history: `chat` or `chat_id`; `limit`; `offset_id` = `next_offset_id` from previous page; `direct`, `sender`; stop at `has_more=false`.
- `get_message` — specific message by `message_id` + `chat`/`chat_id` (media metadata, buttons, links, reactions, reply snippet).
- `get_messages_by_id` — fetch `message_ids` array (1..100) in `chat`/`chat_id`.
- `search_messages` — search inside one chat: `query` required, optional `chat`.
- `search_messages_page` — cursor-paginated message search: `query` required; omit `chat`/`chat_id` for global search or name one chat; `limit` (default 50, max 100); `offset_id` = `next_offset_id`; returns total count.
- `get_draft` — saved draft text of chat (`chat`/`chat_id`); `draft=null` when none.
- `set_draft` — save draft for chat: `chat`/`chat_id` + `text` required; empty text clears; syncs via Telegram.

## 5. Sending, editing, deleting

- `send_message` — send text to explicit `chat`: `chat` + `text` required; optional `reply_to`, `direct`, `sender`, `allow_paid_stars` (if chat charges stars). Returns verified `message_id`.
- `edit_message` — edit own message: `chat`, `message_id`, `text` required. Verified.
- `delete_messages` — delete messages: `chat`, `message_ids` array, `confirm=true` required; `revoke` default true (delete for everyone where allowed), false local only. Result has `verified`.
- `delete_chat_history` — delete whole history (chat stays): `chat`, `confirm=true`; `revoke` default false.
- `leave_chat` — leave group/supergroup/channel: `chat`, `confirm=true`; verified before success.
- `delete_chats` — bulk delete/clear/leave in one call for one `account`: `chats` array of dialog ids/usernames/t.me links (up to 500), single `chat`, or `select_all=true` (all chats of the account's dialog list — private chats, bots, groups, channels, Saved Messages and service chats — like the app's Select all), `confirm=true`; `mode`=`delete` (default, deletes chat; group/channel deleted for both sides when Telegram allows it and the account owns it, otherwise left) | `history` (clear history, keep chat) | `leave` (groups/channels only); `revoke` (default true for delete, false for history) or `both_sides=true`. Each chat waits for Telegram's server response and returns per-chat `action`, `verified`, `deleted`/`left`, or `error`; one failure does not stop the rest.
- `forward_messages` — forward from `from_chat` to `to_chat` with `message_ids` array required; optional `drop_author`, `hide_caption`, `direct`, `sender`, `allow_paid_stars`.
- `pin_message` — pin/unpin one message: `message_id`, `pinned` required; `chat` or `chat_id`. Silent, verified.
- `mark_read` — mark chat read: `chat` required; optional `max_id` to mark only up to that id.
- `press_button` — press inline button on bot message: `chat`, `message_id` required; `button` (text) or `button_index` (0-based). Returns bot answer/alert and changed messages; URL/web-app buttons not opened (`pressed=false`, `url`).
- `send_typing` — send action indicator: `chat`/`chat_id`; `action`=`typing` (default)|`cancel`|`record_audio`|`upload_photo`|`upload_video`|`upload_document`|`choose_sticker`. One-shot.

## 6. Reactions and poll voting

- `get_allowed_reactions` — call before `react`: `chat` required, optional `message_id`, `direct`. Returns `mode` (all|some|none), `source`, `allowed_reactions` (emoji + custom_emoji_id), `custom_emoji_allowed`, `paid_reactions_available`, `max_user_reactions`, `reactions_limit`; with `message_id` also `current_reactions`, `chosen_by_me`, `can_react` / `can_react_reason`.
- `react` — react to message: `chat`, `message_id` required; exactly one of `emoji`, `custom_emoji_id`, `paid_stars_count`; `action`=`add` (default with emoji/custom/paid; merges up to max, replacing earliest at cap)|`remove`|`clear` (default when `emoji=""`); optional `direct`, `big`, `allow_paid_stars` (required with paid). Validated against allowed reactions; result verified (`reactions_after`, `chosen_by_me`, `verified`).
- `vote_poll` — vote in poll message: `message_id` required + `chat`/`chat_id`; `options` array of option indexes as strings (`"0"`,`"1"`) or base64 option values from `get_message` `media.poll.options[].option`; multiple options only for multiple-choice; `retract=true` removes vote.

## 7. Media, files, stickers, GIFs

- `send_media` — unified upload: `chat` required; provide `data_base64` + `file_name` (max 32 MiB decoded) OR `path` of a file on the phone; optional `mime_type`, `as_document`, `caption`, `reply_to`, `allow_paid_stars`. Images sent as photo unless `as_document=true`; others as document. Returns `message_id`.
- `send_photo` — photo from on-phone `path`: `chat`; optional `file_name`, `caption`, `direct`, `sender`, `allow_paid_stars`.
- `send_file` — document file from on-phone `path`: same options as `send_photo`.
- `get_message_media` — download media of one message to the MCP caller only: `message_id` required + `chat`/`chat_id`; options `thumb`, `only_if_downloaded`, `max_bytes` (default 8 MiB, max 32 MiB), `wait_ms` (default 45000, max 90000). Returns image/audio content block or embedded resource blob + metadata. Already-downloaded files return immediately; `only_if_downloaded=true` returns `downloaded=false` if not on phone.
- `get_peer_avatar` — profile photo of user/bot/group/channel as image content block to caller only: `chat`/`chat_id`.
- `list_recent_stickers` — recent stickers with previews/media_id; optional `limit`.
- `list_saved_gifs` — saved GIFs with media_id; optional `limit`.
- `search_gifs` — search GIFs: `query` required, optional `limit`; returns media_id.
- `send_sticker` — `chat`, `media_id` (stable `doc<document_id>` from list/search) required; optional `reply_to`, `direct`, `sender`, `allow_paid_stars`.
- `send_gif` — `chat`, `media_id` required; optional `caption`, `reply_to`, `direct`, `sender`, `allow_paid_stars`.
- `list_sticker_packs` — installed packs in order: id, title, short_name, count, installed/archived/official, stickers[] in pack order with `media_id`, `document_id`, `pack_index`, alt. Options `pack` (title/short_name), `limit_packs` (default 20, max 100), `limit_stickers` (default 50, max 200).
- `search_stickers` — search by `query`/emoji (required), optional `limit` (default 24, max 50); returns stable `media_id`.

## 8. Dialog settings and folders

- `set_dialog_pin` — pin/unpin chat in list: `chat`, `pinned` boolean required; verified.
- `set_dialog_mute` — mute forever/unmute: `chat`, `muted` boolean required; verified.
- `set_dialog_archive` — archive/unarchive: `chat`, `archived` boolean required; verified.
- `set_dialog_flags` — set multiple flags in one call: `chat`/`chat_id` plus any of `pinned`, `archived`, `muted`, `unread_mark`; first failure aborts.
- `block_user` / `unblock_user` — block/unblock private chat user: `chat`, `confirm=true`; reports `verified`.
- `get_allowed_reactions`, `react`, `mark_read`, `send_typing` also affect dialog/message state (above).
- `list_folders` — folders with id, title, member chat_ids, pinned_ids, emoticon.
- `manage_folders` — folder action helper: `action` required (`add`/`remove`/etc. per server), optional `folder_id`, `folder_name`, `chat`.
- `edit_folder` — create (omit `folder_id`, need `title`) or edit (`folder_id` + optional `title`/`chat_ids` full membership replacing old; `confirm=true` required when editing). Pushed to Telegram.
- `delete_folder` — delete folder by `folder_id` + `confirm=true`; chats untouched.
- `reorder_folders` — set display order with `folder_ids` array required.

## 9. Live updates

- `wait_changes` — long-poll change feed. First call without `since` returns current `seq`. Then pass `since=<seq>` with `wait_ms` (default 20000, max 25000). Returns `events[]` (`new_message`, `edit`, `delete`, `read`, `typing`, `presence`, `dialog`; with `seq`, `account`, `chat_id`, `message`/`message_ids` when known; `gap=true` means refetch state) and new `seq`. Optional `chat_id` includes typing names for that dialog; `account` omitted = selected account, `account=-1` = all accounts.

## 10. UI control and screenshots

- `take_screenshot` — capture current phone screen for MCP caller only; optional `chat` (open it first), `wake_screen=true` to wake display (never bypasses lock screen), and `account` to target that account's app (`main:<slot>` / `c2:<slot>`..`c6:<slot>`); without `account` it captures whichever app (main or a clone) is currently on screen.
- `dump_screen` — dump visible elements: text, content description, class, bounds, clickable/scrollable/editable/enabled/checked flags, window index; elements carry index `i` for `tap`/`long_press`. Options `max_elements` (default 140, max 250), `wake_screen`. Reports `all_windows_readable=false` if separate windows cannot be read.
- `open_chat` — visibly open chat on phone: `chat` required; optional `direct`, `sender`.
- `tap` — tap element by `text`, by `index` from `dump_screen`, or by `x`,`y` pixels. Returns whether screen changed and new visible state. Destructive-looking elements require `confirm=true` (alias `allow_destructive=true`) before dispatch.
- `long_press` — long-press by `text`, `index`, or `x`,`y`; same destructive `confirm` rule; returns verified new screen.
- `swipe` — swipe/scroll: `direction`=`up`|`down`|`left`|`right` (up = finger up, content scrolls down) or `x1`,`y1`,`x2`,`y2`; optional `duration_ms` (default 350, max 3000).
- `press_back` — press Back (dismiss menu/dialog first, else previous screen); returns verified screen.
- `type_text` — type into focused field: `text` required; `clear_first=true` replaces content; tap field first if needed.
- `wait_screen` — wait until `text` appears (or screen changes when no text) up to `timeout_ms` (default 5000, max 20000); returns `found` + screen dump.

## 11. Reporting

- `report` — report one post/message or one whole chat: target as `link` (`https://t.me/<username>/<message_id>`, `https://t.me/c/<channel_id>/<message_id>`, or `https://t.me/<username>`), OR `chat`/`chat_id` + `message_id`, OR `chat`/`chat_id` alone. Provide `reason`=`spam|fake|violence|child_abuse|pornography|copyright|illegal_drugs|personal_details|geo_irrelevant|other` (or `option_path`), optional `explanation` (max 1024 chars; may be required by Telegram), and `confirm=true`. `option_path` is array of exact Telegram option texts when deeper choice needed (`report_option_choice_required` error lists options). One report per call; result reports `reported`, `option_path_chosen`, `explanation_sent`.

## 12. Errors and verification

- Tool results are JSON with `ok:true` or `ok:false`. Errors carry Telegram's verbatim `error` when available and structured `code` such as `timeout`, `flood_wait`, `phone_code_invalid`, `app_unreachable`, `chat_write_forbidden`, `reaction_not_allowed`, `explanation_required`, `report_option_choice_required`, `dialogs_loading`.
- For `flood_wait`, wait `flood_wait_seconds` before retrying.
- For sends/edits/deletes, use the returned verified fields/message ids; after a timeout on a mutating call, check state with a read tool before retrying to avoid duplicates.
- Use `wait_changes` instead of polling `read_messages`.
