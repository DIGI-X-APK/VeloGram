---
name: velogram-mcp
description: Full skill for safely and reliably controlling Telegram through the VeloGram MCP server on Danial's phone, including the main app and VeloGram 2-6 clones.
---

# VeloGram MCP Skill

VeloGram is a Telegram Android client running on the user's phone. This MCP server controls the user's own accounts through the real Telegram app. Treat every action as a real action on a real account.

## 1. Start Every Session

1. Call `velo_status` to check connectivity and server readiness.
2. Call `list_accounts` to see every available account across the main app and clones.
3. Confirm the exact `account` reference you will use for each later call.
4. If a tool fails, read the structured error and verify state with a read tool before retrying.

Never assume an account is selected or that a chat is the current screen.

## 2. Account Model

- Accounts are identified by the exact `account` value returned by `list_accounts`.
- On the main app (hub), values look like `main:<slot>` and `c2:<slot>` through `c6:<slot>`.
- A bare integer means the main app slot and is kept for compatibility.
- `slot` is the app's internal slot; gaps mean removed accounts. Never renumber slots.
- `list_accounts` groups accounts as `used` first, then countries by count, then `unknown`; a used account is never counted under a country.
- Filters: `used_only=true`, `group=used`, `group=<ISO>` (for example `FR`), `group=unknown`.
- `apps[]` shows reachability and counts for the main app and clones. A closed clone appears as `reachable=false`; its accounts are not listed.
- `account` is stateless per call. It never changes the phone's selected account unless you explicitly call `switch_account` or a UI-control tool.
- Clones are separate apps with separate accounts and data. A clone call is transparently forwarded through the hub.

## 3. Safety Rules

These rules are mandatory:

- Sends require an explicit chat target. Never fall back to "the current chat" for a send.
- Destructive tools require `confirm=true` and an explicit user order for that exact target: `delete_messages`, `delete_chat_history`, `leave_chat`, `logout_account`, and `report`.
- `logout_account` must name the account by `account` or `phone`; one account per call. Account deletion is not exposed.
- Never invent a phone number, name, message text, chat id, or user id.
- Never read login codes, 2FA passwords, or secrets from chats. Login codes and passwords come only from the user as direct tool arguments. Never repeat them back.
- Media and screenshots are returned only to the MCP caller. Never send them to a chat unless the user explicitly orders that exact send.
- Sending media, reactions, votes, or messages that cost Telegram Stars requires explicit user consent (`allow_paid_stars=true` where supported).
- Before reacting, call `get_allowed_reactions` for that chat. Paid reactions need explicit consent.
- `report` files one report for one explicit post link or chat plus message id, with a reason and optional explanation and `confirm=true`. Never bulk-report. If `report` times out, the report may already have been filed: do not blindly retry.
- Do not claim an action succeeded until the tool reports success; for sends and edits, rely on the verified result.

## 4. Confirmation and Retry Discipline

- Confirmations are for the exact target and action the user ordered. Never reuse a general confirmation for other chats, accounts, or messages.
- A timeout on a send, delete, login, or report may mean the action reached the phone. Verify with a read tool before retrying to avoid duplicates.
- Prefer read tools over destructive retries.
- If an error contains a Telegram flood wait, respect its `flood_wait_seconds`; do not loop.

## 5. Chat Ids and Targets

- Dialog ids are phone-side ids:
  - user or bot: positive id.
  - basic group: negative chat id.
  - channel or supergroup: negative channel id.
  - Saved Messages: `saved`.
  - public chat: `@username` where accepted.
- Bot-API `-100...` ids and telegram-tt `-(10^12+id)` ids are normalized by the server.
- Use `get_current_chat` only to inspect the current or last opened chat. Still pass explicit targets to send tools.
- Use `chat_info` to inspect users, bots, groups, and channels, including public chats that are not joined.
- Use `get_members` for admins, recent members, bots, or search; paginate with `offset` and `limit`.

## 6. Reading Chats and History

- `list_chats`: dialogs of one account, newest first. Supports `folder_id`, `unread_only`, `offset`, `limit`.
- `get_dialogs_page`: direct server page for dialogs when needed.
- `read_messages`: newest-first window of one chat; use `before_id` from the previous page's oldest id until `has_more=false`.
- `read_history`: paginated history with `offset_id = next_offset_id` until `has_more=false`.
- `get_message` and `get_messages_by_id`: fetch specific messages, including media metadata, buttons, links, reactions, and reply snippets.
- `direct=true` reads a channel's direct messages (monoforum); `sender` selects one sender thread where allowed.
- `get_draft` and `set_draft` handle per-chat drafts.
- `search_messages` searches inside one chat; `search_messages_page` is the direct page form.
- `global_search` searches across chats; `search_chats` finds dialogs; `search_peers` finds users, bots, groups, and channels.

## 7. Sending and Editing

- `send_message`: explicit `chat`, exact `text`, optional `reply_to`, `direct`, `sender`.
- `edit_message`: explicit `chat`, `message_id`, new `text`.
- `forward_messages`: forward explicit message ids from an explicit source chat to an explicit target; attribution is preserved.
- `send_photo`, `send_file`, `send_media`: base64 uploads up to 32 MiB decoded, or `path` for a file already on the phone. Include caption/reply options only when requested.
- `send_sticker`, `send_gif`, `list_recent_stickers`, `list_saved_gifs`, `search_gifs`, `list_sticker_packs`, `search_stickers`: use ids returned by the list/search tools.
- `send_typing`: send a typing indicator only when useful; it is not a message.
- `press_button`: press an inline button on a specific message; identify it as the tool requires.
- `react`: call `get_allowed_reactions` first; pass explicit chat and message ids.
- `vote_poll`: vote on a poll; pass explicit chat, message id, and option(s).
- `pin_message`: pin or unpin a message; `set_dialog_pin` pins the chat in the dialog list.
- `mark_read`: mark messages read up to a message id.

## 8. Media and Avatars

- `get_message_media`: download or fetch media to the MCP caller. Use `max_bytes` within the cap; default is 8 MiB, maximum 32 MiB.
- `get_peer_avatar`: fetch an avatar to the MCP caller.
- `send_media` / `send_file` / `send_photo` accept base64 or an on-phone `path`.
- Media results are private to the caller. Check `downloading` and honest error codes; if a download stalls, stop and report the reason instead of looping.

## 9. Live Updates

- Use `wait_changes` with a `seq` cursor instead of polling chats.
- First call without `since` returns the current sequence; pass the returned `next_since` as `since` on the next call.
- `wait_ms` is bounded (maximum 25 seconds). Loop only when the user asks to watch for changes.
- Use `wait_changes` to notice new messages, edits, deletions, read state, reactions, and calls; then read the affected chat explicitly.

## 10. Accounts and Login

- `current_account`: inspect the selected account.
- `switch_account`: switch the phone's selected account by explicit account or phone; verified before success.
- `login_start`: start Add Account for an explicit phone number with `confirm=true`. One flow at a time; expires after 10 minutes. A number already logged in is refused with its slot.
- `login_code`: submit only the code the user gave you. Possible states: `done`, `awaiting_password`, `awaiting_signup`, or structured error.
- `login_password`: submit only the 2FA password the user gave you when state is `awaiting_password`.
- `login_signup`: create a brand-new account with the first and last name the user chose. Pass `accept_terms=true` only with explicit consent after showing the terms.
- `login_resend`, `login_status`, `login_cancel`: manage the single active flow. `login_cancel` also cancels the code with Telegram.
- The selected account is not switched after login unless `switch_to_account=true`.
- After `state=done`, confirm with `list_accounts`.
- `logout_account`: destructive; requires explicit `account` or `phone` and `confirm=true`.

## 11. Folders, Dialog Settings, and Profiles

- `manage_folders`, `list_folders`, `edit_folder`, `delete_folder`, `reorder_folders`: inspect and manage chat folders. Get folder ids before using `folder_id`.
- `set_dialog_mute`, `set_dialog_archive`, `set_dialog_flags`, `set_dialog_pin`: change a dialog's settings.
- `block_user` and `unblock_user`: block or unblock an explicit user.
- `join_chat` and `start_bot`: join a public chat or start an explicit bot.
- `set_profile`: update profile fields as ordered by the user; never invent values.
- `get_me`: current account's own profile.

## 12. UI Control and Screenshots

- UI tools act on the real phone screen and may change the selected account or open screens. Use them only when the user asks for visible phone UI behavior or a screenshot.
- `open_chat`: open a chat visibly on the phone.
- `take_screenshot`: capture the current screen for the MCP caller only. Optional `wake_screen` does not bypass a lock screen.
- `dump_screen`: inspect visible UI text and controls.
- `tap`, `long_press`, `swipe`, `press_back`, `type_text`, `wait_screen`: interact with the visible UI.
- Verify the screen changed with `dump_screen` or `take_screenshot` before claiming a tap worked.
- Destructive UI taps (delete, log out, pay, leave, block) need the user's permission.

## 13. Tool Reference (80 tools)

- Accounts: `list_accounts`, `current_account`, `switch_account`, `logout_account`
- Chats and info: `list_chats`, `get_current_chat`, `chat_info`, `get_members`
- Messages: `read_messages`, `read_history`, `get_message`, `get_messages_by_id`, `get_dialogs_page`
- Sending: `send_message`, `edit_message`, `delete_messages`, `delete_chat_history`, `leave_chat`, `forward_messages`, `send_media`, `send_photo`, `send_file`, `press_button`, `react`, `vote_poll`, `pin_message`, `send_typing`
- Discovery: `search_messages`, `search_messages_page`, `search_chats`, `global_search`, `search_peers`, `get_peer`, `join_chat`, `start_bot`
- Media and avatars: `get_message_media`, `get_peer_avatar`
- Stickers and GIFs: `list_recent_stickers`, `list_saved_gifs`, `search_gifs`, `send_sticker`, `send_gif`, `list_sticker_packs`, `search_stickers`
- Dialog settings: `set_dialog_pin`, `set_dialog_mute`, `set_dialog_archive`, `set_dialog_flags`, `mark_read`, `block_user`, `unblock_user`, `get_draft`, `set_draft`
- Folders: `manage_folders`, `list_folders`, `edit_folder`, `delete_folder`, `reorder_folders`
- Live updates and status: `wait_changes`, `velo_status`
- Profile: `set_profile`, `get_me`
- Login: `login_start`, `login_code`, `login_password`, `login_signup`, `login_resend`, `login_status`, `login_cancel`
- Report: `report`
- UI: `open_chat`, `take_screenshot`, `dump_screen`, `tap`, `long_press`, `swipe`, `press_back`, `type_text`, `wait_screen`

## 14. Error Handling

- Tool results are JSON with `ok:true` or `ok:false`.
- Errors include `error` with Telegram's verbatim text when available and a structured `code` such as `timeout`, `flood_wait`, `phone_code_invalid`, `app_unreachable`, `chat_write_forbidden`, or `dialogs_loading`.
- Read the error, check state with a read tool, then act. Never hide an error or claim success after a failure.
- If an app/clone is unreachable, report it honestly and continue with reachable apps.
