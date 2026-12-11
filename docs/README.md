# Backups Documentation

- **Carpet Rules**:
  - `backupAutoIntervalMinutes` (int, default `0`, options `0, 30, 60, 180, 360`)
  - `backupMaxSlots` (int, default `5`, options `3, 5, 10, 20`)
- **Commands (OP 2)**:
  - `/backup make [comment]` — flush players/chunks/disk and snapshot the world off-thread
  - `/backup list` — list available backup slots
  - `/backup info <slot>` — inspect archive size and comment
  - `/backup delete <slot>` — remove a backup slot
  - `/backup restore <slot> confirm` — stage atomic restore and restart cleanly (standalone mode only)
