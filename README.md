<div align="center">

# MCCExtensions-Backups

**Consistent world snapshot backups and launcher-coordinated staged restores for MCCExtensions (Kisde-Carpet 1.12.2).**

</div>

---

## Features

- Real `/carpet` rules: `backupAutoIntervalMinutes`, `backupMaxSlots`
- OP command: `/backup make [comment] | list | info <slot> | delete <slot> | restore <slot> confirm`
- Consistent snapshots via `WorldSaveService` (main-thread player/chunk flush + `ThreadedFileIOBase` drain + off-thread ZIP)
- Safe launcher-coordinated staged restore in standalone mode; explicit refusal + offline `backup-apply` instructions under MCDReforged

## Installation

Download `backups-<version>.jar` from [Releases](https://github.com/froyln/MCCExtensions-Backups/releases), copy it into `mccextensions/extensions/`, and restart the server.

## License

[MIT License](LICENSE)
