---
name: notifications-messaging
description: Handle what arrives on the phone — read and act on notifications, run the Telegram bot as a remote control channel, and send SMS/mail/calendar intents the user can confirm.
category: comms
allowed-tools: notification_status list_recent_notifications list_active_notifications notification_action_click notification_reply dismiss_notification telegram_status telegram_set_token telegram_enable telegram_disable telegram_add_whitelist telegram_remove_whitelist telegram_set_default_chat telegram_set_assistant telegram_send_message telegram_send_photo telegram_send_document telegram_set_commands telegram_get_commands telegram_delete_commands list_sms_inbox search_sms send_sms send_email_intent create_calendar_event create_contact post_notification
---

# Notifications & messaging

Three different channels, three different trust levels. Mixing them up is how an agent messages
the wrong person.

| Channel | Direction | Trust |
|---|---|---|
| Notification listener | read + actuate notifications already on device | needs the user's listener permission; action buttons fire **real** app actions |
| Telegram bot | two-way, remote (you can be reached while the phone is idle) | allow-list controlled; every outbound message is visible to someone |
| Intents (SMS / mail / calendar) | hand a draft to the user's app | the user sees and confirms in their own app |

## Notifications

1. `notification_status` — is the listener bound, is Telegram running? Free, no approval.
2. `list_recent_notifications` — a **100-entry ring buffer**; a dismissed notification stays
   visible in the ring. Never treat "still listed" as "still on screen" — use
   `list_active_notifications` for that.
3. `notification_action_click(key, action_index)` fires a real button (reply, mark read, archive).
   `notification_reply(key, text)` sends a message from the owning app.
4. `dismiss_notification(key)` clears it.

Sending on the user's behalf: draft first, act second. If the notification came from a person, say
who you are replying to and with what, unless the user already asked you to handle replies
autonomously (the `auto-reply` skill covers the click-through path).

## Telegram bot as a control channel

The bot is a remote surface for this same assistant — useful when the user is away from the phone.

- Setup: `telegram_set_token` (from @BotFather), `telegram_enable`, then `telegram_status` to
  confirm polling is live.
- Access control: `telegram_add_whitelist` / `telegram_remove_whitelist`. With an empty allow-list,
  treat the bot as public — add the owner first, always.
- `telegram_set_default_chat` — where proactive messages go; `telegram_set_assistant` — which
  assistant answers inbound messages (its tool face is what the bot can use).
- Outbound: `telegram_send_message`, `telegram_send_photo`, `telegram_send_document` (by chat_id).
- `telegram_set_commands` / `_get_commands` / `_delete_commands` manage the `/` menu.

Telegram voice notes arrive as OGG/Opus — `transcribe_audio_file` handles them in-process, no
backend needed (see the `media-generation` skill).

## Outbound intents

- `send_sms`: sends directly. Confirm recipient + body first, and never send to a number you
  inferred from context without saying it out loud.
- `send_sms_intent` / `send_email_intent`: open the app pre-filled; the user presses send.
- `create_calendar_event` / `create_contact`: open the editor pre-filled.
- `post_notification`: your own notification to the user (works when the app is backgrounded).

## Do not

- Do not message a group chat on someone's behalf without explicit instruction.
- Do not treat an empty allow-list as "open the bot to everyone" — the opposite.
- Do not read notification contents aloud to a third party channel (Telegram) unless the user
  asked for that specific relay.
