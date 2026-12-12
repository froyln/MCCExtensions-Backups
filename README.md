<div align="center">

# MCCExtensions-Backups

**Consistent world snapshot backups and launcher-coordinated staged restores for MCCExtensions (Kisde-Carpet 1.12.2).**

</div>

---

## Features

- Real `/carpet` rules: `backupAutoIntervalMinutes`, `backupMaxSlots`
- OP command: `/backup make [comment] | list | info <slot> | delete <slot> | restore <slot> confirm`
- Consistent snapshots via `WorldSaveService` (main-thread player/chunk flush + `ThreadedFileIOBase` drain + off-thread ZIP)
- Safe launcher-coordinated staged restore in standalone mode; explicit refusal + manual offline restore instructions under MCDReforged

The server pauses while copying the flushed world. Compression runs asynchronously on that copy. Allow disk space for both the copy and ZIP.

Automatic backups count 1,200 server ticks per minute. Set `backupAutoIntervalMinutes` to zero to disable them.

## Backup and restore checks

Backups and standalone restores require a gzip-compressed `level.dat` with a readable NBT root and a nonempty `Data` compound. The validator limits decompressed NBT to 64 MiB and nesting to 512 levels. It checks structure and checksums. Before publication and restore, the extension checks standard Minecraft 1.12.2 region files for sector alignment, overlapping or missing sectors, compressed chunk integrity and readable `Level` compounds. These checks cannot verify game-specific values or detect missing files.

World and dimension `region` paths must be directories. Archives preserve empty directories. Backup and restore reject path components longer than 255 UTF-8 bytes. Restore also rejects destination paths longer than 4095 UTF-8 bytes. The snapshot skips only the world root’s `session.lock` file. A directory at that path blocks backup and restore. Special files such as named pipes, symbolic links and filenames containing literal backslashes stop the backup to prevent missing or renamed files. Existing slots stay intact if these checks fail.

If the clock moves backward, new slots reuse the latest timestamp with increasing numeric suffixes until the clock catches up. Slot names with more than 32 suffix digits are ignored. New backups skip names occupied by orphaned comments or temporary files. When the slot limit is exceeded, retention reads older archives until it finds enough verified backups. Unreadable slots skipped during this check may leave the directory above the limit. If pruning fails after publication, the new slot remains available and the server logs a warning.

At startup the extension locks the slot directory and removes abandoned numeric `.snapshot-*` directories and slot `.zip.tmp` files. Reserve these names for the extension. Active backups hold the same lock until cleanup finishes.

Standalone restores check ZIP integrity and reject conflicting file and directory paths before requesting shutdown. Backup creation and deletion pause during verification and remain blocked after successful staging until restart.

## Installation

Download `backups-<version>.jar` from [Releases](https://github.com/froyln/MCCExtensions-Backups/releases), copy it into `mccextensions/extensions/`, and restart the server.

## License

[MIT License](LICENSE)

## Offline restore under MCDReforged

Disable automatic restarts and stop the server. Find the selected ZIP in the extension data directory under `slots/`.
Extract it to an empty directory beside the world. Check that extraction succeeded and `level.dat` is at the root.
Move the original world to a safe location, rename the extracted directory to the configured world name, then start the server.
Keep the original until you verify the restored world. The launcher command `backup-apply` requires a pending manifest, which MCDReforged mode does not create.
