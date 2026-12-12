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

## Installation

Download `backups-<version>.jar` from [Releases](https://github.com/froyln/MCCExtensions-Backups/releases), copy it into `mccextensions/extensions/`, and restart the server.

## License

[MIT License](LICENSE)

## Offline restore under MCDReforged

Disable automatic restarts and stop the server. Find the selected ZIP in the extension data directory under `slots/`.
Extract it to an empty directory beside the world. Check that extraction succeeded and `level.dat` is at the root.
Move the original world to a safe location, rename the extracted directory to the configured world name, then start the server.
Keep the original until you verify the restored world. The launcher command `backup-apply` requires a pending manifest, which MCDReforged mode does not create.
