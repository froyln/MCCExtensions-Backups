# Backups Documentation

- **Carpet Rules**:
  - `backupAutoIntervalMinutes` (int, default `0`, options `0, 30, 60, 180, 360`)
  - `backupMaxSlots` (int, default `5`, options `3, 5, 10, 20`)
- **Commands (OP 2)**:
  - `/backup make [comment]` — announce the backup to the server before saving, then reply to the sender with the slot and total elapsed seconds
  - `/backup list` — show numbered slots and comments, newest first
  - `/backup info <slot>` — show the comment and size in MB or GB (1,024 MB per GB)
  - `/backup delete <slot>` — preview the backup selected for permanent deletion
  - `/backup restore` — show numbered slots and comments. Select a slot ID to suggest a preview command.
  - `/backup restore <slot>` — preview the comment and confirmation command. Use the full slot ID because row numbers change as backups are added.
  - `/backup confirm` — confirm your latest delete or restore request within 60 seconds. Click the green command in chat to include its request ID, then press Enter. Old links cannot confirm newer requests. Opening the restore menu clears the prior request. Restoring restarts the server and requires standalone mode.

Press Tab after `/backup restore ` or `/backup delete ` to see newest-first suggestions such as `slot-20261215-120000#Backup_De_Prueba`. Spaces appear as underscores only in suggestions. Both commands use the slot ID before `#` and still accept a bare ID. Slots without a comment show only the ID.
