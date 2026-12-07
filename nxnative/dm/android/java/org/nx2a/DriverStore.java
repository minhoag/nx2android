package org.nx2a;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.system.Os;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class DriverStore {
    private static final Object LOCK = new Object();
    private static final String DIR = "gpu_driver", CFG = "config.txt", SESSION = "last_session.txt";
    private static final String META_BUNDLED_DRIVER = "org.nx2a.bundled_driver_name";
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final int MAX_META = 64 * 1024, MAX_CFG = 4096, MAX_ENTRIES = 64;
    private static final String[] HOOKS = {
        "libadrenotools.so", "libhook_impl.so", "libmain_hook.so",
        "libfile_redirect_hook.so", "libgsl_alloc_hook.so"
    };
    // Process-wide pin of the custom slot active when native Vulkan startup began.
    // Once pinned, in-game changes never delete this slot; cleanup is bounded to at most
    // pinnedSlot + the newly selected next-launch slot, and stale slots are removed on next clean launch.
    private static boolean launchPinned;
    private static String pinnedSlot;

    enum Mode { DEFAULT, SYSTEM, CUSTOM }

    static final class State {
        final Mode mode;
        final String libraryName, displayName, slotName;

        State(Mode mode, String libraryName, String displayName, String slotName) {
            this.mode = mode;
            this.libraryName = libraryName;
            this.displayName = displayName;
            this.slotName = slotName;
        }

        String summary(Context context) {
            if (mode == Mode.SYSTEM) return "System Default";
            if (mode == Mode.CUSTOM) {
                return displayName != null && !displayName.equals(libraryName)
                        ? "Imported: " + displayName + " (" + libraryName + ")"
                        : "Imported: " + libraryName;
            }
            String bundled = bundledDriverName(context);
            return bundled != null ? bundled : "System Default";
        }
    }

    private DriverStore() {}

    static boolean hasAdrenotools(Context context) {
        String libDir = context.getApplicationInfo().nativeLibraryDir;
        if (libDir == null || libDir.isEmpty()) return false;
        File dir = new File(libDir);
        for (String h : HOOKS) if (!new File(dir, h).isFile()) return false;
        return true;
    }

    static String bundledDriverName(Context context) {
        try {
            ApplicationInfo info = context.getPackageManager()
                    .getApplicationInfo(context.getPackageName(), PackageManager.GET_META_DATA);
            Bundle meta = info != null ? info.metaData : null;
            String name = meta != null ? meta.getString(META_BUNDLED_DRIVER) : null;
            if (name != null) {
                name = name.trim();
                if (!name.isEmpty()) return name;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    static void pinLaunchSlot(Context context) {
        boolean scheduleCleanup = false;
        synchronized (LOCK) {
            if (!launchPinned) {
                State st = loadLocked(context);
                if (Build.VERSION.SDK_INT >= 30) {
                    st = handleApi30LaunchLocked(context, st);
                }
                pinnedSlot = st.mode == Mode.CUSTOM ? st.slotName : null;
                launchPinned = true;
                scheduleCleanup = true;
            }
        }
        if (scheduleCleanup) cleanupStaleAsync(context);
    }

    private static final class SessionMarker {
        final int pid;
        final String proc, slot;
        final long startMs;

        SessionMarker(int pid, String proc, long startMs, String slot) {
            this.pid = pid;
            this.proc = proc;
            this.startMs = startMs;
            this.slot = slot;
        }
    }

    private static final class Api30ExitCheck {
        private static final long CLOCK_SKEW_MS = 5_000L;
        private static final long FUTURE_SKEW_MS = 60_000L;

        static String currentProcessName(Context context) {
            String name = Application.getProcessName();
            return (name != null && !name.isEmpty()) ? name : context.getPackageName();
        }

        static boolean didPreviousSessionCrash(Context context, SessionMarker prev,
                                               int currentPid, String currentProc, long nowMs) {
            if (prev == null || prev.pid <= 0 || prev.pid == currentPid) return false;
            if (prev.proc == null || !prev.proc.equals(currentProc) || prev.startMs <= 0) return false;
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            List<ApplicationExitInfo> reasons;
            try {
                reasons = am.getHistoricalProcessExitReasons(context.getPackageName(), prev.pid, 0);
            } catch (RuntimeException e) {
                Log.e("nx2a", "[RED] Failed to query process exit history", e);
                return false;
            }
            if (reasons == null || reasons.isEmpty()) return false;
            ApplicationExitInfo match = null;
            for (ApplicationExitInfo info : reasons) {
                if (info == null || info.getPid() != prev.pid) continue;
                if (!prev.proc.equals(info.getProcessName())) continue;
                long ts = info.getTimestamp();
                if (ts < prev.startMs - CLOCK_SKEW_MS || ts > nowMs + FUTURE_SKEW_MS) continue;
                if (match != null) return false; // ambiguous exit history
                match = info;
            }
            if (match == null) return false;
            int reason = match.getReason();
            return reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                    || reason == ApplicationExitInfo.REASON_CRASH;
        }
    }

    private static State handleApi30LaunchLocked(Context context, State st) {
        SessionMarker prev = readSessionMarkerLocked(context);
        int currentPid = Process.myPid();
        String currentProc = Api30ExitCheck.currentProcessName(context);
        long nowMs = System.currentTimeMillis();

        if (st.mode == Mode.CUSTOM && prev != null && st.slotName.equals(prev.slot)
                && Api30ExitCheck.didPreviousSessionCrash(context, prev, currentPid, currentProc, nowMs)) {
            clearSessionMarkerLocked(context);
            try {
                State reverted = setSystemLocked(context);
                Log.w("nx2a", "Previous custom GPU driver session crashed; reverted to System Default");
                return reverted;
            } catch (Exception e) {
                Log.e("nx2a", "[RED] Failed to revert crashed GPU driver to System Default", e);
                return st;
            }
        }

        if (st.mode == Mode.CUSTOM) {
            try {
                Path root = ensureRoot(context);
                String content = "pid=" + currentPid
                        + "\nproc=" + currentProc
                        + "\nstart=" + nowMs
                        + "\nslot=" + st.slotName + "\n";
                writeFileAtomic(root, SESSION, content);
            } catch (Exception e) {
                Log.e("nx2a", "[RED] Failed to record GPU driver session marker", e);
            }
        } else {
            clearSessionMarkerLocked(context);
        }
        return st;
    }

    private static SessionMarker readSessionMarkerLocked(Context context) {
        try {
            Path root = context.getFilesDir().toPath().resolve(DIR);
            Path file = root.resolve(SESSION);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(file) > MAX_CFG) {
                return null;
            }
            byte[] raw;
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                raw = readBounded(in, MAX_CFG, "Driver session marker too large");
            }
            int pid = -1;
            long startMs = -1;
            String proc = "", slot = "";
            for (String ln : new String(raw, StandardCharsets.UTF_8).split("\n")) {
                ln = ln.trim();
                if (ln.startsWith("pid=")) pid = Integer.parseInt(ln.substring(4));
                else if (ln.startsWith("proc=")) proc = ln.substring(5);
                else if (ln.startsWith("start=")) startMs = Long.parseLong(ln.substring(6));
                else if (ln.startsWith("slot=")) slot = ln.substring(5);
            }
            if (pid > 0 && startMs > 0 && !proc.isEmpty() && validSlot(slot)) {
                return new SessionMarker(pid, proc, startMs, slot);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void clearSessionMarkerLocked(Context context) {
        try {
            Path root = context.getFilesDir().toPath().resolve(DIR);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
            Path file = root.resolve(SESSION);
            if (!Files.isSymbolicLink(file)) Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }

    static void cleanupStaleAsync(Context context) {
        Context appCtx = context.getApplicationContext();
        new Thread(() -> {
            synchronized (LOCK) {
                try {
                    Path root = appCtx.getFilesDir().toPath().resolve(DIR);
                    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
                    State st = loadLocked(appCtx);
                    cleanupSlots(root, st.mode == Mode.CUSTOM ? st.slotName : null);
                } catch (Exception ignored) {
                }
            }
        }, "gpu-driver-cleanup").start();
    }

    static State load(Context context) {
        synchronized (LOCK) {
            return loadLocked(context);
        }
    }

    private static State loadLocked(Context context) {
        try {
            Path root = context.getFilesDir().toPath().resolve(DIR);
            Path cfg = root.resolve(CFG);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(cfg, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(cfg) > MAX_CFG) {
                return new State(Mode.DEFAULT, null, null, null);
            }
            byte[] raw;
            try (InputStream in = Files.newInputStream(cfg, LinkOption.NOFOLLOW_LINKS)) {
                raw = readBounded(in, MAX_CFG, "Driver config too large");
            }
            String mode = "", slot = "", lib = "", name = "";
            for (String ln : new String(raw, StandardCharsets.UTF_8).split("\n")) {
                ln = ln.trim();
                if (ln.startsWith("mode=")) mode = ln.substring(5);
                else if (ln.startsWith("slot=")) slot = ln.substring(5);
                else if (ln.startsWith("lib=")) lib = ln.substring(4);
                else if (ln.startsWith("name=")) name = ln.substring(5);
            }
            if ("system".equals(mode)) return new State(Mode.SYSTEM, null, null, null);
            if ("custom".equals(mode) && validSlot(slot) && validLib(lib)) {
                Path so = root.resolve(slot).resolve(lib);
                if (Files.isDirectory(root.resolve(slot), LinkOption.NOFOLLOW_LINKS)
                        && Files.isRegularFile(so, LinkOption.NOFOLLOW_LINKS)
                        && (Os.lstat(so.toString()).st_mode & 0222) == 0) {
                    return new State(Mode.CUSTOM, lib, cleanName(name, lib), slot);
                }
            }
        } catch (Exception ignored) {
        }
        return new State(Mode.DEFAULT, null, null, null);
    }

    static State setSystem(Context context) throws Exception {
        synchronized (LOCK) {
            return setSystemLocked(context);
        }
    }

    private static State setSystemLocked(Context context) throws Exception {
        Path root = ensureRoot(context);
        writeConfigAtomic(root, "mode=system\n");
        clearSessionMarkerLocked(context);
        cleanupSlots(root, null);
        return new State(Mode.SYSTEM, null, null, null);
    }

    static State resetDefault(Context context) throws Exception {
        synchronized (LOCK) {
            Path root = context.getFilesDir().toPath().resolve(DIR);
            if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                Path cfg = root.resolve(CFG);
                if (!Files.isSymbolicLink(cfg)) Files.deleteIfExists(cfg);
                clearSessionMarkerLocked(context);
                cleanupSlots(root, null);
            }
            return new State(Mode.DEFAULT, null, null, null);
        }
    }

    static State importZip(Context context, Uri uri) throws Exception {
        synchronized (LOCK) {
            if (!hasAdrenotools(context)) {
                throw new IOException("This APK does not include libadrenotools hooks");
            }
            Path root = ensureRoot(context);
            String id = UUID.randomUUID().toString();
            String slotName = "slot-" + id;
            Path stage = root.resolve(".stage-" + id), slotDir = root.resolve(slotName);
            Files.createDirectory(stage);
            Os.chmod(stage.toString(), 0700);
            boolean renamed = false, published = false;
            try {
                byte[] metaBytes = null, elf = new byte[64], buf = new byte[65536];
                String metaDir = null, soDir = null, soName = null;
                Path stagedSo = null;
                int elfRead = 0, entries = 0;
                long total = 0;
                Set<String> seen = new HashSet<>();

                InputStream rawIn = context.getContentResolver().openInputStream(uri);
                if (rawIn == null) throw new IOException("Cannot open selected ZIP");
                InputStream limited = new FilterInputStream(rawIn) {
                    long count;
                    @Override public int read() throws IOException {
                        int b = in.read();
                        if (b >= 0 && ++count > MAX_BYTES) throw new IOException("Driver ZIP exceeds 64 MiB limit");
                        return b;
                    }
                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        int n = in.read(b, off, len);
                        if (n > 0 && (count += n) > MAX_BYTES) throw new IOException("Driver ZIP exceeds 64 MiB limit");
                        return n;
                    }
                };
                try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(limited, 65536))) {
                    ZipEntry e;
                    while ((e = zip.getNextEntry()) != null) {
                        if (++entries > MAX_ENTRIES) throw new IOException("Driver ZIP has too many entries");
                        String path = checkZipPath(e, seen);
                        if (e.isDirectory()) {
                            if (zip.read() != -1) throw new IOException("ZIP directory entry contains data");
                            zip.closeEntry();
                            continue;
                        }
                        int slash = path.lastIndexOf('/');
                        String dir = slash >= 0 ? path.substring(0, slash) : "";
                        String base = slash >= 0 ? path.substring(slash + 1) : path;
                        int depth = slash >= 0 ? path.split("/", -1).length : 1;

                        if (base.equals("meta.json")) {
                            if (depth > 2) throw new IOException("meta.json must be at ZIP root or in one folder");
                            if (metaBytes != null) throw new IOException("ZIP contains multiple meta.json files");
                            metaBytes = readBounded(zip, MAX_META, "meta.json exceeds 64 KiB limit");
                            if ((total += metaBytes.length) > MAX_BYTES) throw new IOException("Driver ZIP exceeds 64 MiB limit");
                            metaDir = dir;
                        } else if (base.endsWith(".so")) {
                            if (depth > 2) throw new IOException("Driver .so must be at ZIP root or in one folder");
                            if (soName != null) throw new IOException("ZIP contains multiple .so libraries");
                            if (!validLib(base)) throw new IOException("Invalid driver library name: " + base);
                            stagedSo = stage.resolve(base);
                            try (FileOutputStream out = new FileOutputStream(stagedSo.toFile())) {
                                int n;
                                while ((n = zip.read(buf)) != -1) {
                                    if ((total += n) > MAX_BYTES) throw new IOException("Driver library exceeds 64 MiB limit");
                                    if (elfRead < elf.length) {
                                        int take = Math.min(n, elf.length - elfRead);
                                        System.arraycopy(buf, 0, elf, elfRead, take);
                                        elfRead += take;
                                    }
                                    out.write(buf, 0, n);
                                }
                                out.getFD().sync();
                            }
                            soDir = dir;
                            soName = base;
                        } else {
                            int n;
                            while ((n = zip.read(buf)) != -1) {
                                if ((total += n) > MAX_BYTES) throw new IOException("Driver ZIP exceeds 64 MiB limit");
                            }
                        }
                        zip.closeEntry();
                    }
                }

                if (entries == 0) throw new IOException("Selected file is not a valid ZIP or is empty");
                if (metaBytes == null) throw new IOException("Driver ZIP is missing meta.json");
                if (soName == null || stagedSo == null) throw new IOException("Driver ZIP has no .so library");
                if (!metaDir.equals(soDir)) throw new IOException("meta.json and " + soName + " must be in the same folder");
                checkArm64Elf(elf, elfRead);

                JSONObject meta;
                try { meta = new JSONObject(new String(metaBytes, StandardCharsets.UTF_8)); }
                catch (JSONException ex) { throw new IOException("Malformed meta.json: " + ex.getMessage()); }
                if (meta.has("schemaVersion")) {
                    Object sv = meta.opt("schemaVersion");
                    if (!(sv instanceof Integer) || ((Integer) sv) != 1) throw new IOException("Unsupported meta.json schemaVersion");
                }
                String libName = meta.optString("libraryName", "").trim();
                if (!validLib(libName) || !libName.equals(soName)) {
                    throw new IOException("meta.json libraryName does not match " + soName);
                }
                if (meta.has("minApi")) {
                    Object api = meta.opt("minApi");
                    if (!(api instanceof Integer)) throw new IOException("Invalid minApi in meta.json");
                    if (Build.VERSION.SDK_INT < (Integer) api) {
                        throw new IOException("Driver requires Android API " + api + " (device is API " + Build.VERSION.SDK_INT + ")");
                    }
                }
                String displayName = cleanName(meta.optString("name", ""), libName);

                Os.chmod(stagedSo.toString(), 0400);
                Os.rename(stage.toString(), slotDir.toString());
                renamed = true;
                writeConfigAtomic(root, "mode=custom\nslot=" + slotName + "\nlib=" + libName + "\nname=" + displayName + "\n");
                clearSessionMarkerLocked(context);
                published = true;
                cleanupSlots(root, slotName);
                return new State(Mode.CUSTOM, libName, displayName, slotName);
            } finally {
                if (!published) {
                    if (renamed) deleteQuietly(slotDir);
                    deleteQuietly(stage);
                }
            }
        }
    }

    private static Path ensureRoot(Context context) throws Exception {
        Path root = context.getFilesDir().toPath().resolve(DIR);
        if (Files.isSymbolicLink(root)) throw new IOException("Unsafe private GPU driver directory");
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(root);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe private GPU driver directory");
        Os.chmod(root.toString(), 0700);
        return root;
    }

    private static void writeConfigAtomic(Path root, String content) throws Exception {
        writeFileAtomic(root, CFG, content);
    }

    private static void writeFileAtomic(Path root, String fileName, String content) throws Exception {
        Path target = root.resolve(fileName), tmp = root.resolve(fileName + "." + UUID.randomUUID() + ".tmp");
        if (Files.isSymbolicLink(target)) throw new IOException("Unsafe private GPU driver file: " + fileName);
        try {
            try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Os.chmod(tmp.toString(), 0600);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
        }
    }

    private static void cleanupSlots(Path root, String keepSlot) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                if (n.startsWith(".stage-")) {
                    deleteQuietly(p);
                } else if (n.startsWith("slot-") && !n.equals(keepSlot) && !n.equals(pinnedSlot)) {
                    deleteQuietly(p);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static String checkZipPath(ZipEntry e, Set<String> seen) throws IOException {
        String name = e.getName();
        if (name == null || name.isEmpty() || name.startsWith("/") || name.matches("^[A-Za-z]:.*")
                || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) throw new IOException("Invalid ZIP path");
        String path = e.isDirectory() ? name.substring(0, name.length() - 1) : name;
        if (path.isEmpty()) throw new IOException("Invalid ZIP path");
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new IOException("Invalid ZIP path");
        }
        if (!seen.add(path)) throw new IOException("Duplicate ZIP entry: " + path);
        return path;
    }

    private static byte[] readBounded(InputStream in, int limit, String msg) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > limit) throw new IOException(msg);
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void checkArm64Elf(byte[] h, int len) throws IOException {
        int eType = len >= 20 ? (h[16] & 0xff) | ((h[17] & 0xff) << 8) : 0;
        int eMach = len >= 20 ? (h[18] & 0xff) | ((h[19] & 0xff) << 8) : 0;
        if (len < 64 || h[0] != 0x7f || h[1] != 'E' || h[2] != 'L' || h[3] != 'F'
                || h[4] != 2 || h[5] != 1 || eType != 3 || eMach != 183) {
            throw new IOException("Driver library is not an ARM64 Android shared library (.so)");
        }
    }

    private static boolean validLib(String s) {
        return s != null && s.length() >= 4 && s.length() <= 128 && !s.contains("..") && s.matches("[A-Za-z0-9][A-Za-z0-9._-]*\\.so");
    }

    private static boolean validSlot(String s) {
        return s != null && s.length() <= 80 && s.matches("slot-[A-Za-z0-9_-]+");
    }

    private static String cleanName(String raw, String fallback) {
        if (raw == null) return fallback;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 120; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        String s = sb.toString().trim();
        return s.isEmpty() ? fallback : s;
    }

    private static void deleteQuietly(Path p) {
        try {
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
            if (Files.isSymbolicLink(p) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(p);
                return;
            }
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                for (Path child : ds) deleteQuietly(child);
            }
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
    }
}
