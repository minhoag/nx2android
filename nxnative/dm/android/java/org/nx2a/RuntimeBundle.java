package org.nx2a;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class RuntimeBundle {
    private static final int LIMIT = 4 * 1024 * 1024;
    private static final Object MIGRATION_LOCK = new Object();

    private RuntimeBundle() {}

    private static final class Entry {
        final String path, hash;
        final long size;

        Entry(JSONObject json, boolean cleanup) throws Exception {
            path = json.getString("path");
            hash = json.getString("sha256");
            size = json.getLong("size");
            String suffix = cleanup ? "(sites|cuts|obs)\\.tsv" : "(patched\\.bin|fixups\\.tsv|gates\\.tsv|compat\\.tsv)";
            boolean module = path.matches("mods/[A-Za-z0-9_-]+\\." + suffix);
            boolean payload = path.equals("mods/nro.tsv") || path.equals("mods/compat.tsv") || path.equals("fpslock.tsv")
                    || path.equals("shaders.dmsv") || path.equals("nintendo_ext.ttf");
            if ((!module && !(cleanup ? path.equals("mods/build_src.sha256") : payload))
                    || size < 0 || !hash.matches("[0-9a-f]{64}"))
                throw new IOException("Invalid runtime manifest entry: " + path);
        }
    }

    private static final class FileSizeEntry {
        final String rel;
        final byte[] utf8;
        final long size;

        FileSizeEntry(String rel, long size) {
            this.rel = rel;
            this.utf8 = rel.getBytes(StandardCharsets.UTF_8);
            this.size = size;
        }
    }

    static byte[] readSmall(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (out.size() + n > LIMIT) throw new IOException("Runtime manifest too large");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format("%02x", b & 255));
        return out.toString();
    }

    private static boolean isHex64(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static boolean hasMigrations(JSONObject manifest) {
        JSONArray migrations = manifest.optJSONArray("migrations");
        return migrations != null && migrations.length() > 0;
    }

    private static boolean isExactMatch(Context context, String bundleId, JSONObject manifest, JSONObject data) {
        if (manifest.optInt("format", -1) != 1 || !context.getPackageName().equals(manifest.optString("package", "")))
            return false;
        String profile = manifest.optString("profile_h", "");
        String titleId = manifest.optString("title_id", "");
        String version = manifest.optString("version", "");
        if (titleId.isEmpty() || version.isEmpty()) return false;
        if (!titleId.equals(data.optString("title_id"))
                || !version.equals(data.optString("version"))
                || ((data.has("runtime_bundle") || !profile.isEmpty()) && !profile.equals(data.optString("profile_h")))
                || (data.has("package") && !context.getPackageName().equals(data.optString("package"))))
            return false;
        if (hasMigrations(manifest)) {
            Object pkgObj = data.opt("package");
            Object rbObj = data.opt("runtime_bundle");
            if (!data.has("package") || !(pkgObj instanceof String) || !context.getPackageName().equals(pkgObj))
                return false;
            return data.has("runtime_bundle") && (rbObj instanceof String) && bundleId.equals(rbObj);
        }
        if (data.has("runtime_bundle") && !bundleId.equals(data.optString("runtime_bundle")))
            return false;
        return true;
    }

    private static boolean matchesAuthorizedPredecessor(JSONObject manifest, JSONObject data) {
        JSONArray migrations = manifest.optJSONArray("migrations");
        if (migrations == null || migrations.length() == 0) return false;
        Object actualProfileObj = data.opt("profile_h");
        if (!(actualProfileObj instanceof String) || !isHex64((String) actualProfileObj)) return false;
        String actualProfile = (String) actualProfileObj;
        boolean hasActualRb = data.has("runtime_bundle");
        String actualRb = null;
        if (hasActualRb) {
            Object actualRbObj = data.opt("runtime_bundle");
            if (!(actualRbObj instanceof String) || !isHex64((String) actualRbObj)) return false;
            actualRb = (String) actualRbObj;
        }

        for (int i = 0; i < migrations.length(); i++) {
            JSONObject entry = migrations.optJSONObject(i);
            if (entry == null) continue;
            String expectedProfile = entry.optString("profile_h", "");
            if (!isHex64(expectedProfile) || !expectedProfile.equals(actualProfile)) continue;
            boolean expectedHasRb = entry.has("runtime_bundle") && !entry.isNull("runtime_bundle");
            if (expectedHasRb) {
                String expectedRb = entry.optString("runtime_bundle", "");
                if (isHex64(expectedRb) && hasActualRb && expectedRb.equals(actualRb)) return true;
            } else if (!hasActualRb) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesManifestDataIdentity(JSONObject manifest, JSONObject data) {
        JSONObject expected = manifest.optJSONObject("data_identity");
        if (expected == null || !expected.has("romfs") || !expected.has("romfs_overrides")) return false;
        JSONObject expectedOverrides = expected.optJSONObject("romfs_overrides");
        if (expectedOverrides == null) return false;

        if (expected.isNull("romfs")) {
            if (data.has("parts")) {
                Object partsObj = data.opt("parts");
                if (!(partsObj instanceof JSONObject) || ((JSONObject) partsObj).has("RomFS")) return false;
            }
        } else {
            JSONObject expectedRomfs = expected.optJSONObject("romfs");
            if (expectedRomfs == null) return false;
            Object expFiles = expectedRomfs.opt("files"), expBytes = expectedRomfs.opt("bytes"), expKey = expectedRomfs.opt("key");
            if (!(expFiles instanceof Integer || expFiles instanceof Long)
                    || !(expBytes instanceof Integer || expBytes instanceof Long)
                    || !(expKey instanceof String)) return false;
            long files = ((Number) expFiles).longValue(), bytes = ((Number) expBytes).longValue();
            String key = (String) expKey;
            if (files < 0 || bytes < 0 || !isHex64(key)) return false;

            JSONObject parts = data.optJSONObject("parts");
            JSONObject actualRomfs = parts == null ? null : parts.optJSONObject("RomFS");
            if (actualRomfs == null) return false;
            Object actFiles = actualRomfs.opt("files"), actBytes = actualRomfs.opt("bytes"), actKey = actualRomfs.opt("key");
            if (!(actFiles instanceof Integer || actFiles instanceof Long)
                    || !(actBytes instanceof Integer || actBytes instanceof Long)
                    || !(actKey instanceof String)) return false;
            if (((Number) actFiles).longValue() != files
                    || ((Number) actBytes).longValue() != bytes
                    || !key.equals(actKey)) return false;
        }

        if (!data.has("romfs_overrides")) {
            return expectedOverrides.length() == 0;
        }
        Object overridesObj = data.opt("romfs_overrides");
        if (!(overridesObj instanceof JSONObject)) return false;
        JSONObject actualOverrides = (JSONObject) overridesObj;
        if (actualOverrides.length() != expectedOverrides.length()) return false;
        Iterator<String> keys = expectedOverrides.keys();
        while (keys.hasNext()) {
            String rel = keys.next();
            Object expHash = expectedOverrides.opt(rel), actHash = actualOverrides.opt(rel);
            if (!(expHash instanceof String) || !(actHash instanceof String)) return false;
            if (!isHex64((String) expHash) || !expHash.equals(actHash)) return false;
        }
        return true;
    }

    private static boolean isAuthorizedMigrationCandidate(Context context, JSONObject manifest, JSONObject data) {
        if (manifest.optInt("format", -1) != 1) return false;
        String pkg = context.getPackageName();
        String titleId = manifest.optString("title_id", "");
        String version = manifest.optString("version", "");
        if (pkg.isEmpty() || titleId.isEmpty() || version.isEmpty()) return false;
        if (!pkg.equals(manifest.optString("package", "")) || !pkg.equals(data.optString("package", "")))
            return false;
        if (!titleId.equals(data.optString("title_id", "")) || !version.equals(data.optString("version", "")))
            return false;
        return matchesAuthorizedPredecessor(manifest, data) && matchesManifestDataIdentity(manifest, data);
    }

    static void validateData(Context context, byte[] raw, byte[] source) throws Exception {
        JSONObject manifest = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        JSONObject data = new JSONObject(new String(source, StandardCharsets.UTF_8));
        if (manifest.getInt("format") != 1 || !manifest.getString("package").equals(context.getPackageName()))
            throw new IOException("Runtime manifest format or package mismatch");
        String bundleId = hex(MessageDigest.getInstance("SHA-256").digest(raw));
        if (isExactMatch(context, bundleId, manifest, data) || isAuthorizedMigrationCandidate(context, manifest, data))
            return;
        if (data.has("runtime_bundle") && !bundleId.equals(data.optString("runtime_bundle")))
            throw new IOException("External game data runtime bundle does not match this APK");
        throw new IOException("External game data identity does not match the bundled runtime");
    }

    static void validateData(Context context, byte[] source) throws Exception {
        try (InputStream in = context.getAssets().open("runtime/manifest.json")) {
            validateData(context, readSmall(in), source);
        }
    }

    public static boolean checkData(android.app.Activity activity, String romfs) {
        File external = activity.getExternalFilesDir(null);
        String path = external == null ? "external files directory" : external.getAbsolutePath();
        try {
            if (external == null) throw new IOException("External game data is unavailable");
            byte[] manifestRaw;
            try (InputStream in = activity.getAssets().open("runtime/manifest.json")) {
                manifestRaw = readSmall(in);
            }
            byte[] raw;
            try (InputStream in = Files.newInputStream(external.toPath().resolve("nx2a-data.json"), LinkOption.NOFOLLOW_LINKS)) {
                raw = readSmall(in);
            }
            JSONObject manifest = new JSONObject(new String(manifestRaw, StandardCharsets.UTF_8));
            JSONObject data = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            String bundleId = hex(MessageDigest.getInstance("SHA-256").digest(manifestRaw));
            boolean exact = isExactMatch(activity, bundleId, manifest, data);
            boolean migrating = !exact && isAuthorizedMigrationCandidate(activity, manifest, data);
            if (!exact && !migrating) {
                validateData(activity, manifestRaw, raw);
            }
            Path own = external.toPath().resolve("RomFS");
            boolean isOwnRomfs = new File(romfs).getCanonicalFile().equals(own.toFile().getCanonicalFile());
            if (migrating) {
                if (!isOwnRomfs)
                    throw new IOException("Migration requires app-owned RomFS");
                if (Files.isSymbolicLink(external.toPath()) || !Files.isDirectory(external.toPath(), LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Unsafe external data directory");
                if (Files.isSymbolicLink(own))
                    throw new IOException("Unsafe RomFS symlink");
                JSONObject expected = manifest.getJSONObject("data_identity");
                if (expected.isNull("romfs")) {
                    if (Files.exists(own, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(own, LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("Unsafe RomFS entry");
                } else {
                    if (!Files.isDirectory(own, LinkOption.NOFOLLOW_LINKS))
                        throw new java.nio.file.NoSuchFileException(own.toString());
                    try (DirectoryStream<Path> ignored = Files.newDirectoryStream(own)) {}
                }
            } else if (isOwnRomfs) {
                try {
                    Files.readAttributes(own, BasicFileAttributes.class);
                    try (DirectoryStream<Path> ignored = Files.newDirectoryStream(own)) {}
                } catch (java.nio.file.NoSuchFileException e) {
                    if (data.has("parts") && data.getJSONObject("parts").has("RomFS")) throw e;
                }
            }
            return true;
        } catch (Exception e) {
            String reason = e instanceof java.nio.file.NoSuchFileException ? "Game data is missing"
                    : e instanceof java.nio.file.AccessDeniedException || e instanceof SecurityException ? "Game data is not accessible"
                    : "Game data is invalid or unreadable";
            android.util.Log.e("nx2a", "[RED] " + reason + ": " + path, e);
            activity.startActivity(new android.content.Intent(activity, DataImportActivity.class)
                    .putExtra("error", reason + ": " + e.getMessage() + "\nExpected location: " + path));
            return false;
        }
    }

    private static void collectRomfsEntries(Path dir, String prefix, List<FileSizeEntry> out) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) {
                BasicFileAttributes attrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink())
                    throw new IOException("Symlink not permitted in RomFS: " + child.getFileName());
                String name = child.getFileName().toString();
                String rel = prefix.isEmpty() ? name : prefix + "/" + name;
                if (attrs.isDirectory()) {
                    collectRomfsEntries(child, rel, out);
                } else if (attrs.isRegularFile()) {
                    out.add(new FileSizeEntry(rel, attrs.size()));
                } else {
                    throw new IOException("Unsupported entry in RomFS: " + rel);
                }
            }
        }
    }

    private static int compareUtf8(byte[] a, byte[] b) {
        int lim = Math.min(a.length, b.length);
        for (int i = 0; i < lim; i++) {
            int d = (a[i] & 0xff) - (b[i] & 0xff);
            if (d != 0) return d;
        }
        return Integer.compare(a.length, b.length);
    }

    private static String sha256File(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[1024 * 1024];
        try (InputStream in = Channels.newInputStream(Files.newByteChannel(path,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            int n;
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
        }
        return hex(digest.digest());
    }

    private static void verifyInstalledLayout(Path externalRoot, JSONObject manifest) throws Exception {
        if (Files.isSymbolicLink(externalRoot) || !Files.isDirectory(externalRoot, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Unsafe external data directory");
        JSONObject expected = manifest.getJSONObject("data_identity");
        JSONObject expectedOverrides = expected.getJSONObject("romfs_overrides");
        Path romfsDir = externalRoot.resolve("RomFS");

        if (expected.isNull("romfs")) {
            if (Files.exists(romfsDir, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(romfsDir) || !Files.isDirectory(romfsDir, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Unsafe RomFS entry");
                List<FileSizeEntry> entries = new ArrayList<>();
                collectRomfsEntries(romfsDir, "", entries);
                if (!entries.isEmpty())
                    throw new IOException("Installed RomFS is not empty");
            }
        } else {
            if (Files.isSymbolicLink(romfsDir) || !Files.isDirectory(romfsDir, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Installed RomFS directory is missing or unsafe");
            JSONObject expectedRomfs = expected.getJSONObject("romfs");
            long expFiles = expectedRomfs.getLong("files");
            long expBytes = expectedRomfs.getLong("bytes");
            String expKey = expectedRomfs.getString("key");

            List<FileSizeEntry> entries = new ArrayList<>();
            collectRomfsEntries(romfsDir, "", entries);
            Collections.sort(entries, (a, b) -> compareUtf8(a.utf8, b.utf8));
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long totalBytes = 0;
            for (FileSizeEntry entry : entries) {
                totalBytes += entry.size;
                digest.update(entry.utf8);
                digest.update((byte) '\t');
                digest.update(Long.toString(entry.size).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            if (entries.size() != expFiles || totalBytes != expBytes || !expKey.equals(hex(digest.digest()))) {
                throw new IOException("Installed RomFS layout does not match expected data identity");
            }
        }

        if (expectedOverrides.length() > 0) {
            if (Files.isSymbolicLink(romfsDir) || !Files.isDirectory(romfsDir, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Installed RomFS directory is missing for overrides");
            Iterator<String> keys = expectedOverrides.keys();
            while (keys.hasNext()) {
                String rel = keys.next();
                if (rel.isEmpty() || rel.startsWith("/") || rel.contains("\\") || rel.indexOf('\0') >= 0)
                    throw new IOException("Invalid override path: " + rel);
                String[] parts = rel.split("/", -1);
                Path target = romfsDir;
                for (int i = 0; i < parts.length; i++) {
                    String part = parts[i];
                    if (part.isEmpty() || part.equals(".") || part.equals(".."))
                        throw new IOException("Invalid override path: " + rel);
                    target = target.resolve(part);
                    if (Files.isSymbolicLink(target))
                        throw new IOException("Unsafe override symlink: " + rel);
                    if (i < parts.length - 1 && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("Missing override directory: " + rel);
                }
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Missing override file: " + rel);
                String expectedHash = expectedOverrides.getString(rel);
                if (!isHex64(expectedHash) || !expectedHash.equals(sha256File(target)))
                    throw new IOException("Override content mismatch: " + rel);
            }
        }
    }

    private static void migrateDataManifest(Path externalRoot, byte[] expectedOriginal, String profileH, String bundleId) throws Exception {
        synchronized (MIGRATION_LOCK) {
            Path marker = externalRoot.resolve("nx2a-data.json");
            if (Files.isSymbolicLink(marker) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Unsafe destination manifest");
            byte[] currentRaw;
            try (InputStream in = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
                currentRaw = readSmall(in);
            }
            if (!MessageDigest.isEqual(currentRaw, expectedOriginal))
                throw new IOException("External game data changed during migration");

            JSONObject updated = new JSONObject(new String(currentRaw, StandardCharsets.UTF_8));
            updated.put("profile_h", profileH);
            updated.put("runtime_bundle", bundleId);
            byte[] outBytes = (updated.toString(2) + "\n").getBytes(StandardCharsets.UTF_8);

            Path temp = externalRoot.resolve("nx2a-data.json.migrate-" + UUID.randomUUID() + ".tmp");
            try {
                try (FileChannel ch = FileChannel.open(temp,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer buf = ByteBuffer.wrap(outBytes);
                    while (buf.hasRemaining()) ch.write(buf);
                    ch.force(true);
                }
                if (Files.isSymbolicLink(marker))
                    throw new IOException("Unsafe destination manifest");
                byte[] recheckRaw;
                try (InputStream in = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
                    recheckRaw = readSmall(in);
                }
                if (!MessageDigest.isEqual(recheckRaw, expectedOriginal))
                    throw new IOException("External game data changed before migration commit");
                try {
                    Files.move(temp, marker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    android.system.Os.rename(temp.toString(), marker.toString());
                }
            } finally {
                try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
            }
        }
    }

    private static boolean matches(InputStream in, Entry entry, FileOutputStream out) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[1024 * 1024];
        long size = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            size += n;
            if (size > entry.size) return false;
            digest.update(buffer, 0, n);
            if (out != null) out.write(buffer, 0, n);
        }
        return size == entry.size && hex(digest.digest()).equals(entry.hash);
    }

    static void removeStage(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
                for (Path child : children) removeStage(child);
            }
        }
        Files.delete(path);
    }

    private static void verifyRoot(Path root, byte[] manifest, List<Entry> files) throws Exception {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid private runtime cache; clear the app's runtime cache");
        Path marker = root.resolve("manifest.json");
        try (InputStream in = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
            if (!MessageDigest.isEqual(manifest, readSmall(in)))
                throw new IOException("Invalid private runtime cache manifest");
        }
        for (Entry entry : files) {
            Path path = root.resolve(entry.path);
            if (!Files.isDirectory(path.getParent(), LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid private runtime cache: " + entry.path);
            try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                if (!matches(in, entry, null)) throw new IOException("Invalid private runtime cache: " + entry.path);
            }
        }
    }

    private static void cleanup(Path root, List<Entry> entries) {
        for (Entry entry : entries) {
            Path path = root.resolve(entry.path);
            try {
                if (Files.isSymbolicLink(root) || (entry.path.startsWith("mods/")
                        && !Files.isDirectory(root.resolve("mods"), LinkOption.NOFOLLOW_LINKS))
                        || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                boolean match;
                try (InputStream in = Channels.newInputStream(Files.newByteChannel(path,
                        StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                    match = matches(in, entry, null);
                }
                BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (match && before.fileKey() != null && before.fileKey().equals(after.fileKey())
                        && before.size() == after.size() && before.lastModifiedTime().equals(after.lastModifiedTime())
                        && !Files.isSymbolicLink(root.resolve("mods"))) {
                    Files.delete(path);
                }
            } catch (Exception ignored) {
            }
        }
        try {
            Path mods = root.resolve("mods");
            if (Files.isDirectory(mods, LinkOption.NOFOLLOW_LINKS)) Files.delete(mods);
        } catch (DirectoryNotEmptyException ignored) {
        } catch (IOException ignored) {
        }
    }

    public static String prepare(Context context) throws Exception {
        InputStream manifestStream;
        try {
            manifestStream = context.getAssets().open("runtime/manifest.json");
        } catch (FileNotFoundException e) {
            return null;
        }
        byte[] raw;
        try (InputStream in = manifestStream) { raw = readSmall(in); }
        JSONObject manifest = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        if (manifest.getInt("format") != 1 || !manifest.getString("package").equals(context.getPackageName()))
            throw new IOException("Runtime manifest format or package mismatch");
        String id = hex(MessageDigest.getInstance("SHA-256").digest(raw));
        boolean migrationEnabled = hasMigrations(manifest);
        List<Entry> files = new ArrayList<>(), cleanup = new ArrayList<>();
        Set<String> paths = new HashSet<>();
        JSONArray payload = manifest.getJSONArray("files"), reports = manifest.getJSONArray("cleanup");
        for (int i = 0; i < payload.length(); i++) {
            Entry entry = new Entry(payload.getJSONObject(i), false);
            if (!paths.add(entry.path)) throw new IOException("Duplicate runtime entry: " + entry.path);
            files.add(entry); cleanup.add(entry);
        }
        if (!paths.contains("mods/main.patched.bin") || !paths.contains("mods/main.fixups.tsv"))
            throw new IOException("Runtime manifest is missing the main module");
        for (int i = 0; i < reports.length(); i++) {
            Entry entry = new Entry(reports.getJSONObject(i), true);
            if (!paths.add(entry.path)) throw new IOException("Duplicate runtime entry: " + entry.path);
            cleanup.add(entry);
        }

        File external = context.getExternalFilesDir(null);
        if (external == null) throw new IOException("External game data is unavailable");
        byte[] dataRaw;
        try (InputStream in = Files.newInputStream(external.toPath().resolve("nx2a-data.json"), LinkOption.NOFOLLOW_LINKS)) {
            dataRaw = readSmall(in);
        }
        JSONObject data = new JSONObject(new String(dataRaw, StandardCharsets.UTF_8));
        boolean exact = isExactMatch(context, id, manifest, data);
        boolean migrating = !exact && isAuthorizedMigrationCandidate(context, manifest, data);
        if (!exact && !migrating) {
            validateData(context, raw, dataRaw);
        }
        if (migrating) {
            verifyInstalledLayout(external.toPath(), manifest);
        }

        Path parent = context.getFilesDir().toPath().resolve("runtime");
        if (Files.isSymbolicLink(parent)) throw new IOException("Invalid private runtime cache directory");
        Files.createDirectories(parent);
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid private runtime cache directory");
        Path root = parent.resolve(id);
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            verifyRoot(root, raw, files);
        } else {
            Path stage = Files.createTempDirectory(parent, id + ".partial-");
            try {
                for (Entry entry : files) {
                    Path path = stage.resolve(entry.path);
                    Files.createDirectories(path.getParent());
                    try (InputStream in = context.getAssets().open("runtime/" + entry.path);
                         FileOutputStream out = new FileOutputStream(path.toFile())) {
                        if (!matches(in, entry, out)) throw new IOException("Runtime asset mismatch: " + entry.path);
                        out.getFD().sync();
                    }
                }
                try (FileOutputStream out = new FileOutputStream(stage.resolve("manifest.json").toFile())) {
                    out.write(raw);
                    out.getFD().sync();
                }
                android.system.Os.rename(stage.toString(), root.toString());
            } finally {
                if (Files.exists(stage, LinkOption.NOFOLLOW_LINKS)) removeStage(stage);
            }
        }
        if (migrating) {
            migrateDataManifest(external.toPath(), dataRaw, manifest.getString("profile_h"), id);
        }
        if (!migrationEnabled) {
            cleanup(external.toPath(), cleanup);
        }
        return root.toAbsolutePath().toString();
    }
}
