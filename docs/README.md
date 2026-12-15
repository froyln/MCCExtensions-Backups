# Backups Documentation

- **Carpet Rules**:
  - `backupAutoIntervalMinutes` (int, default `0`, options `0, 30, 60, 180, 360`)
  - `backupMaxSlots` (int, default `5`, options `3, 5, 10, 20`)
- **Commands (OP 2)**:
  - `/backup make [comment]` — announce the backup to the server before saving, then reply to the sender with the slot and total elapsed seconds
  - `/backup list` — show numbered slots and comments, newest first
  - `/backup info <slot>` — show the comment and size in MB or GB (1,024 MB per GB)
  - `/backup delete <slot>` — remove a backup slot
  - `/backup restore` — show numbered slots and comments. Select a slot ID to suggest a preview command.
  - `/backup restore <slot>` — preview the comment and confirmation command. Use the full slot ID because row numbers change as backups are added.
  - `/backup restore <slot> confirm` — stage atomic restore and restart cleanly (standalone mode only)
