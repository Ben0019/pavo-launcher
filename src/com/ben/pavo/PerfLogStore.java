package com.ben.pavo;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;

/**
 * Process-wide, bounded history of performance sessions.
 *
 * <p>All disk work (loading once, JSON serialization, temp+backup atomic save,
 * fsync and retention cleanup) runs on a single background thread. Callers only
 * mutate the in-memory copy under a short lock, and receive deep copies from
 * {@link #entries()} so a live session can never race the writer.</p>
 */
final class PerfLogStore {
    private static final int MAX_ENTRIES = 200;
    private static final int FORMAT_VERSION = 2;
    private static final String FILE_NAME = "performance_logs.json";
    private static volatile PerfLogStore instance;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final File file;
    private final File backup;
    private final Object lock = new Object();
    private final java.util.Set<Long> deletedBeforeLoad = new java.util.HashSet<>();
    private boolean clearBeforeLoad;
    /** Internal entries are replaced, never mutated, after insertion. */
    private final List<PerfLogEntry> entries = new ArrayList<>();
    private final ExecutorService io;
    private final CopyOnWriteArrayList<Runnable> loadedListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Runnable> changeListeners = new CopyOnWriteArrayList<>();
    private boolean loadScheduled;
    private boolean loaded;
    private boolean saveScheduled;
    private boolean dirty;
    private boolean closed;

    static PerfLogStore get(Context c) {
        if (c == null) return null;
        PerfLogStore existing = instance;
        if (existing != null) return existing;
        synchronized (PerfLogStore.class) {
            existing = instance;
            if (existing == null) {
                Context app = c.getApplicationContext();
                if (app == null) app = c;
                existing = new PerfLogStore(app);
                instance = existing;
            }
            return existing;
        }
    }

    PerfLogStore(Context c) {
        Context app = c == null ? null : c.getApplicationContext();
        if (app == null) app = c;
        File dir = app == null ? null : app.getFilesDir();
        if (dir == null && app != null) dir = app.getCacheDir();
        file = dir == null ? new File(FILE_NAME) : new File(dir, FILE_NAME);
        backup = new File(file.getParentFile(), FILE_NAME + ".bak");
        ThreadFactory factory = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "PerfLogStore");
                t.setDaemon(true);
                return t;
            }
        };
        io = Executors.newSingleThreadExecutor(factory);
        ensureLoadScheduled();
    }

    private void ensureLoadScheduled() {
        synchronized (lock) {
            if (loaded || loadScheduled || closed) return;
            loadScheduled = true;
            try {
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        loadFromDiskOnce();
                    }
                });
            } catch (RejectedExecutionException ignored) {
                loadScheduled = false;
                loaded = true;
            }
        }
    }

    /** Load the persisted file once. Repeated calls are intentionally no-ops. */
    void load() {
        ensureLoadScheduled();
    }

    boolean isLoaded() {
        synchronized (lock) {
            return loaded;
        }
    }

    /** Run on the main thread once the one-time disk load has completed. */
    void whenLoaded(Runnable callback) {
        if (callback == null) return;
        boolean runNow;
        synchronized (lock) {
            runNow = loaded;
            if (!runNow) {
                loadedListeners.add(callback);
                ensureLoadScheduled();
                return;
            }
        }
        if (runNow) MAIN.post(callback);
    }

    void addChangeListener(Runnable listener) {
        if (listener != null && !changeListeners.contains(listener)) {
            changeListeners.add(listener);
        }
    }

    void removeChangeListener(Runnable listener) {
        if (listener != null) changeListeners.remove(listener);
    }

    List<PerfLogEntry> entries() {
        List<PerfLogEntry> snapshot;
        synchronized (lock) {
            snapshot = new ArrayList<>(entries.size());
            for (PerfLogEntry e : entries) snapshot.add(e.copy());
        }
        sort(snapshot);
        return snapshot;
    }

    void addOrUpdate(PerfLogEntry entry) {
        if (entry == null || entry.id <= 0) return;
        PerfLogEntry copy = entry.copy();
        copy.trimHistories();
        synchronized (lock) {
            deletedBeforeLoad.remove(copy.id);
            boolean replaced = false;
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).id == copy.id) {
                    entries.set(i, copy);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) entries.add(copy);
            sort(entries);
            while (entries.size() > MAX_ENTRIES) {
                entries.remove(entries.size() - 1);
            }
            requestSaveLocked();
        }
        notifyChanged();
    }

    void delete(final long id) {
        if (id <= 0) return;
        boolean changed = false;
        synchronized (lock) {
            if (!loaded) deletedBeforeLoad.add(id);
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).id == id) {
                    entries.remove(i);
                    changed = true;
                    break;
                }
            }
            if (changed) requestSaveLocked();
        }
        if (changed) notifyChanged();
    }

    /** Remove saved sessions older than the global retention window. */
    void cleanupAll(final int hours) {
        if (hours <= 0) return;
        ensureLoadScheduled();
        final long cutoff = System.currentTimeMillis() - hours * 60L * 60L * 1000L;
        try {
            io.execute(new Runnable() {
                @Override
                public void run() {
                    boolean changed = false;
                    synchronized (lock) {
                        for (int i = entries.size() - 1; i >= 0; i--) {
                            PerfLogEntry e = entries.get(i);
                            if (e.startMs > 0 && e.startMs < cutoff) {
                                entries.remove(i);
                                changed = true;
                            }
                        }
                        if (changed) requestSaveLocked();
                    }
                    if (changed) notifyChanged();
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    void clear() {
        synchronized (lock) {
            if (!loaded) clearBeforeLoad = true;
            if (entries.isEmpty()) return;
            entries.clear();
            requestSaveLocked();
        }
        notifyChanged();
    }

    /** Queue an asynchronous snapshot save; safe to call from any thread. */
    void save() {
        synchronized (lock) {
            requestSaveLocked();
        }
    }

    private void requestSaveLocked() {
        dirty = true;
        if (saveScheduled || closed) return;
        saveScheduled = true;
        try {
            io.execute(saveRunnable);
        } catch (RejectedExecutionException ignored) {
            saveScheduled = false;
        }
    }

    private final Runnable saveRunnable = new Runnable() {
        @Override
        public void run() {
            while (true) {
                List<PerfLogEntry> snapshot;
                synchronized (lock) {
                    if (!dirty) {
                        saveScheduled = false;
                        return;
                    }
                    dirty = false;
                    // Internal entries are immutable after insert, so a shallow
                    // snapshot is safe and serialization/fsync stay off this lock.
                    snapshot = new ArrayList<>(entries);
                }
                boolean ok = writeSnapshot(snapshot);
                synchronized (lock) {
                    if (dirty && ok) continue;
                    saveScheduled = false;
                    return;
                }
            }
        }
    };

    private boolean writeSnapshot(List<PerfLogEntry> snapshot) {
        File temp = null;
        File backupTemp = null;
        try {
            JSONArray arr = new JSONArray();
            for (PerfLogEntry e : snapshot) arr.put(e.toJson());
            JSONObject root = new JSONObject();
            root.put("version", FORMAT_VERSION);
            root.put("savedAt", System.currentTimeMillis());
            root.put("entries", arr);
            byte[] bytes = root.toString().getBytes(StandardCharsets.UTF_8);

            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            temp = File.createTempFile(".perf-log-", ".tmp", parent);
            writeSynced(temp, bytes);

            if (file.isFile()) {
                try {
                    backupTemp = File.createTempFile(".perf-bak-", ".tmp", parent);
                    copySynced(file, backupTemp);
                    if (!backupTemp.renameTo(backup)) {
                        // Windows-style replace semantics are not needed on
                        // Android, but be safe if a stale backup exists.
                        backup.delete();
                        backupTemp.renameTo(backup);
                    }
                    backupTemp = null;
                } catch (Throwable ignored) {
                    if (backupTemp != null) backupTemp.delete();
                    backupTemp = null;
                }
            }
            if (!temp.renameTo(file)) throw new java.io.IOException("rename failed");
            temp = null;
            return true;
        } catch (Throwable t) {
            android.util.Log.w("AuroraPerfLog", "save failed", t);
            return false;
        } finally {
            if (temp != null) temp.delete();
            if (backupTemp != null) backupTemp.delete();
        }
    }

    private static void writeSynced(File target, byte[] bytes) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(target)) {
            fos.write(bytes);
            fos.flush();
            fos.getFD().sync();
        }
    }

    private static void copySynced(File from, File to) throws Exception {
        try (FileInputStream in = new FileInputStream(from);
             FileOutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            out.getFD().sync();
        }
    }

    private void loadFromDiskOnce() {
        List<PerfLogEntry> disk = null;
        if (file.isFile()) disk = readFile(file);
        if (disk == null && backup.isFile()) disk = readFile(backup);
        if (disk == null) disk = new ArrayList<>();
        sort(disk);
        if (disk.size() > MAX_ENTRIES) {
            disk = new ArrayList<>(disk.subList(0, MAX_ENTRIES));
        }

        List<Runnable> callbacks;
        List<Runnable> changes;
        synchronized (lock) {
            loaded = true;
            loadScheduled = false;
            if (clearBeforeLoad) {
                disk.clear();
                clearBeforeLoad = false;
            } else if (!deletedBeforeLoad.isEmpty()) {
                for (int i = disk.size() - 1; i >= 0; i--) {
                    if (deletedBeforeLoad.contains(disk.get(i).id)) disk.remove(i);
                }
            }
            deletedBeforeLoad.clear();
            if (entries.isEmpty()) {
                entries.clear();
                entries.addAll(disk);
            } else {
                // A live session may have been added before the background
                // load finished; keep it and merge the older persisted rows.
                List<PerfLogEntry> merged = new ArrayList<>(entries);
                for (PerfLogEntry e : disk) {
                    boolean exists = false;
                    for (PerfLogEntry cur : merged) {
                        if (cur.id == e.id) {
                            exists = true;
                            break;
                        }
                    }
                    if (!exists) merged.add(e);
                }
                sort(merged);
                while (merged.size() > MAX_ENTRIES) {
                    merged.remove(merged.size() - 1);
                }
                entries.clear();
                entries.addAll(merged);
            }
            callbacks = new ArrayList<>(loadedListeners);
            loadedListeners.clear();
            changes = new ArrayList<>(changeListeners);
        }
        for (Runnable r : callbacks) MAIN.post(r);
        notifyChanged(changes);
    }

    private List<PerfLogEntry> readFile(File source) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(source), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            if (sb.length() == 0) return new ArrayList<>();
            String text = sb.toString().trim();
            JSONArray arr = null;
            if (text.startsWith("[")) {
                arr = new JSONArray(text);
            } else {
                JSONObject root = new JSONObject(text);
                arr = root.optJSONArray("entries");
            }
            if (arr == null) return null;
            List<PerfLogEntry> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                try {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    PerfLogEntry e = PerfLogEntry.fromJson(o);
                    if (e == null || e.id <= 0) continue;
                    e.trimHistories();
                    out.add(e);
                } catch (Throwable ignored) {
                    // Skip only the malformed row; keep the rest of the file.
                }
            }
            return out;
        } catch (Throwable t) {
            android.util.Log.w("AuroraPerfLog", "load failed: " + source.getName(), t);
            return null;
        }
    }

    private void notifyChanged() {
        notifyChanged(new ArrayList<>(changeListeners));
    }

    private void notifyChanged(List<Runnable> listeners) {
        if (listeners == null || listeners.isEmpty()) return;
        for (final Runnable r : listeners) {
            MAIN.post(r);
        }
    }

    private static void sort(List<PerfLogEntry> list) {
        Collections.sort(list, new Comparator<PerfLogEntry>() {
            @Override
            public int compare(PerfLogEntry a, PerfLogEntry b) {
                return Long.compare(b.startMs, a.startMs);
            }
        });
    }
}
