package dev.mccextensions.backups;

import dev.mccextensions.api.Extension;
import dev.mccextensions.api.ExtensionContext;
import dev.mccextensions.api.WorldContext;
import dev.mccextensions.api.event.TickEvent;
import dev.mccextensions.api.command.CommandCompletions;
import dev.mccextensions.api.command.CommandSpec;
import dev.mccextensions.api.command.TextComponent;
import dev.mccextensions.api.rule.RuleCategoryTag;
import dev.mccextensions.api.rule.RuleDefinition;
import dev.mccextensions.api.rule.RuleHandle;
import dev.mccextensions.api.rule.ValidationResult;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.math.BigInteger;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletableFuture;
import java.util.Comparator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class BackupsExtension implements Extension {
    private static final DateTimeFormatter SLOT_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private ExtensionContext ctx;
    private Path backupsDir;
    private volatile String levelName = "world";
    private int elapsedTicks;
    private RuleHandle<Integer> maxSlots;
    private final AtomicBoolean busy = new AtomicBoolean(false);

    @Override
    public void onInitialize(ExtensionContext ctx) throws Exception {
        this.ctx = ctx;
        this.backupsDir = ctx.dataDirectory().resolve("slots");
        Files.createDirectories(backupsDir);

        RuleHandle<Integer> autoIntervalMinutes = ctx.rules().register(RuleDefinition.integer("backupAutoIntervalMinutes", 0)
                .desc("Automatic backup interval in minutes (0 disables automatic backups)")
                .categories(RuleCategoryTag.FEATURE)
                .tags("backups")
                .options(0, 30, 60, 180, 360)
                .validator((c, v) -> v >= 0 && v <= 10080
                        ? ValidationResult.accept()
                        : ValidationResult.reject("Must be 0..10080 minutes"))
                .build());

        this.maxSlots = ctx.rules().register(RuleDefinition.integer("backupMaxSlots", 5)
                .desc("Maximum backup slots retained before pruning oldest")
                .categories(RuleCategoryTag.FEATURE)
                .tags("backups")
                .options(3, 5, 10, 20)
                .validator((c, v) -> v >= 1 && v <= 100
                        ? ValidationResult.accept()
                        : ValidationResult.reject("Must be 1..100"))
                .build());

        ctx.events().subscribe(TickEvent.class, event -> {
            if (event.phase() != TickEvent.Phase.END) return;
            int minutes = autoIntervalMinutes.get();
            if (minutes == 0) {
                elapsedTicks = 0;
                return;
            }
            if (++elapsedTicks < minutes * 1200 || busy.get()) return;
            elapsedTicks = 0;
            try {
                startBackup("Automatic backup").whenComplete((slot, failure) -> {
                    if (failure != null) ctx.logger().warning("Automatic backup failed: " + failure);
                });
            } catch (Exception failure) {
                ctx.logger().warning("Automatic snapshot failed: " + failure);
            }
        });

        ctx.commands().register(CommandSpec.builder("backup")
                .usage("/backup <make [comment]|list|info <slot>|delete <slot>|restore <slot> confirm>")
                .requiredOpLevel(2)
                .completer(c -> {
                    if (c.args().length <= 1) {
                        String p = c.args().length == 0 ? "" : c.args()[0];
                        return CommandCompletions.matchingPrefix(p, "make", "list", "info", "delete", "restore");
                    }
                    if (c.args().length == 2 && ("info".equalsIgnoreCase(c.args()[0])
                            || "delete".equalsIgnoreCase(c.args()[0])
                            || "restore".equalsIgnoreCase(c.args()[0]))) {
                        return CommandCompletions.matchingPrefix(c.args()[1], listSlotNames());
                    }
                    if (c.args().length == 3 && "restore".equalsIgnoreCase(c.args()[0])) {
                        return CommandCompletions.matchingPrefix(c.args()[2], "confirm");
                    }
                    return Collections.emptyList();
                })
                .executor(c -> {
                    if (c.args().length == 0 || "list".equalsIgnoreCase(c.args()[0])) {
                        List<String> slots = listSlotNames();
                        if (slots.isEmpty()) {
                            c.sender().sendMessage("[Backups] No backups available.");
                        } else {
                            c.sender().sendMessage("[Backups] Slots (" + slots.size() + "/" + maxSlots.get() + "): " + String.join(", ", slots));
                        }
                        return;
                    }
                    String sub = c.args()[0];
                    if ("make".equalsIgnoreCase(sub)) {
                        String comment = c.args().length > 1 ? String.join(" ", java.util.Arrays.copyOfRange(c.args(), 1, c.args().length)) : "";
                        startBackup(comment).whenComplete((slot, failure) -> ctx.server().runOnMainThread(() ->
                                c.sender().sendMessage(failure == null ? "[Backups] Created backup slot: " + slot
                                        : "[Backups] Backup failed: " + failure)));
                    } else if ("info".equalsIgnoreCase(sub) && c.args().length >= 2) {
                        Path zip = resolveSlot(c.args()[1]);
                        if (!Files.isRegularFile(zip)) {
                            c.sender().sendMessage("[Backups] Unknown slot: " + c.args()[1]);
                            return;
                        }
                        Path commentFile = backupsDir.resolve(c.args()[1] + ".txt");
                        String comment = Files.isRegularFile(commentFile)
                                ? new String(Files.readAllBytes(commentFile), StandardCharsets.UTF_8).trim()
                                : "(none)";
                        c.sender().sendMessage("[Backups] " + c.args()[1] + " size=" + Files.size(zip) + " bytes, comment=" + comment);
                    } else if ("delete".equalsIgnoreCase(sub) && c.args().length >= 2) {
                        Path zip = resolveSlot(c.args()[1]);
                        boolean deleted = Files.deleteIfExists(zip);
                        Files.deleteIfExists(backupsDir.resolve(c.args()[1] + ".txt"));
                        c.sender().sendMessage(deleted ? "[Backups] Deleted slot " + c.args()[1] : "[Backups] Slot not found: " + c.args()[1]);
                    } else if ("restore".equalsIgnoreCase(sub) && c.args().length >= 3 && "confirm".equalsIgnoreCase(c.args()[2])) {
                        Path zip = resolveSlot(c.args()[1]);
                        if (!Files.isRegularFile(zip)) {
                            c.sender().sendMessage("[Backups] Unknown slot: " + c.args()[1]);
                            return;
                        }
                        if (ctx.lifecycle().isManagedByExternalSupervisor()) {
                            c.sender().sendMessage("[Backups] Live restore is disabled under MCDReforged. Stop the server and disable automatic restarts. Extract " + zip.getFileName()
                                    + " into an empty directory, verify level.dat, then move the old world aside and rename the extracted directory to " + levelName + " before starting.");
                            return;
                        }
                        ctx.messages().broadcast(TextComponent.plain("[Backups] Staging restore of slot " + c.args()[1] + "; restarting server..."), "backups");
                        ctx.lifecycle().requestStagedRestore(zip, levelName, true);
                    } else {
                        c.sender().sendMessage("Usage: /backup <make [comment]|list|info <slot>|delete <slot>|restore <slot> confirm>");
                    }
                })
                .build());
    }

    @Override
    public void onWorldsLoaded(WorldContext context) {
        this.levelName = context.levelName();
    }

    public String makeBackup(String comment) throws Exception {
        return startBackup(comment).get();
    }

    private CompletableFuture<String> startBackup(String comment) throws Exception {
        if (!busy.compareAndSet(false, true)) {
            throw new IllegalStateException("A backup operation is already in progress");
        }
        CompletableFuture<String> result = new CompletableFuture<>();
        try {
            int limit = maxSlots.get();
            Path snapshot = Files.createTempDirectory(backupsDir, ".snapshot-");
            result.whenComplete((slot, failure) -> {
                try (Stream<Path> files = Files.walk(snapshot)) {
                    for (Path file : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) {
                        Files.deleteIfExists(file);
                    }
                } catch (IOException e) {
                    ctx.logger().warning("Cannot clean snapshot " + snapshot + ": " + e);
                } finally {
                    busy.set(false);
                }
            });
            ctx.worldSave().withConsistentSnapshot(world -> {
                try (Stream<Path> files = Files.walk(world)) {
                    for (Path file : (Iterable<Path>) files::iterator) {
                        if ("session.lock".equals(file.getFileName().toString())) continue;
                        if (!file.equals(world)) Files.copy(file, snapshot.resolve(world.relativize(file)));
                    }
                }
            });
            ctx.scheduler().runAsync(() -> {
                try {
                    result.complete(writeArchive(snapshot, comment, limit));
                } catch (Exception failure) {
                    result.completeExceptionally(failure);
                }
            });
            return result;
        } catch (Exception failure) {
            result.completeExceptionally(failure);
            busy.set(false);
            throw failure;
        }
    }

    private String writeArchive(Path snapshot, String comment, int limit) throws IOException {
        String slotId = nextSlot("slot-" + SLOT_FMT.format(Instant.now()), listSlotNames());
        Path targetZip = backupsDir.resolve(slotId + ".zip");
        Path tmpZip = backupsDir.resolve(slotId + ".zip.tmp");
        try {
            zipDirectory(snapshot, tmpZip);
            Files.move(tmpZip, targetZip);
        } finally {
            Files.deleteIfExists(tmpZip);
        }
        if (comment != null && !comment.trim().isEmpty()) {
            Files.write(backupsDir.resolve(slotId + ".txt"), comment.trim().getBytes(StandardCharsets.UTF_8));
        }
        pruneOldSlots(limit);
        return slotId;
    }

    public List<String> listSlotNames() {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(backupsDir)) {
            s.filter(p -> p.getFileName().toString().endsWith(".zip"))
             .map(p -> p.getFileName().toString().replaceFirst("[.]zip$", ""))
             .filter(name -> name.matches("slot-[0-9]{8}-[0-9]{6}(-[0-9]+)?"))
             .sorted(BackupsExtension::newestFirst)
             .forEach(out::add);
        } catch (IOException ignored) {
        }
        return out;
    }

    static String nextSlot(String base, List<String> newestFirst) {
        for (String slot : newestFirst) {
            if (slot.startsWith(base)) return base + "-" + suffix(slot).add(BigInteger.ONE);
        }
        return base;
    }

    static int newestFirst(String left, String right) {
        int time = right.substring(0, 20).compareTo(left.substring(0, 20));
        if (time != 0) return time;
        return suffix(right).compareTo(suffix(left));
    }

    private static BigInteger suffix(String slot) {
        return slot.length() == 20 ? BigInteger.ZERO : new BigInteger(slot.substring(21));
    }

    private Path resolveSlot(String slotId) {
        Path p = backupsDir.resolve(slotId + ".zip").normalize();
        if (!p.startsWith(backupsDir.normalize())) {
            throw new SecurityException("Invalid slot name: " + slotId);
        }
        return p;
    }

    private void pruneOldSlots(int limit) throws IOException {
        List<String> slots = listSlotNames();
        for (int i = limit; i < slots.size(); i++) {
            Files.deleteIfExists(backupsDir.resolve(slots.get(i) + ".zip"));
            Files.deleteIfExists(backupsDir.resolve(slots.get(i) + ".txt"));
        }
    }

    private static void zipDirectory(Path sourceDir, Path zipOut) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipOut.toFile()));
             Stream<Path> walk = Files.walk(sourceDir)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (Files.isDirectory(p)) continue;
                String rel = sourceDir.relativize(p).toString().replace('\\', '/');
                zos.putNextEntry(new ZipEntry(rel));
                Files.copy(p, zos);
                zos.closeEntry();
            }
        }
    }
}
