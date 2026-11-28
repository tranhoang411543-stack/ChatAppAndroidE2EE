package com.chatapp.android.storage;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Private avatar cache scoped to the viewing account and the profile owner. */
public final class PeerAvatarCache {
    private static final int MAX_AVATAR_BYTES = 512 * 1024;
    private final File directory;
    private final Map<String, Long> generations = new HashMap<>();

    public PeerAvatarCache(Context context) {
        if (context == null) throw new IllegalArgumentException("context is required.");
        directory = new File(context.getApplicationContext().getFilesDir(), "peer-avatars");
    }

    public synchronized long generationFor(String viewerAccountId, String peerUserId) {
        String key = key(viewerAccountId, peerUserId);
        Long generation = generations.get(key);
        if (generation == null) {
            generations.put(key, 0L);
            return 0L;
        }
        return generation;
    }

    public synchronized CachedAvatar load(String viewerAccountId, String peerUserId) {
        File file;
        try {
            file = cacheFile(viewerAccountId, peerUserId);
        } catch (IllegalArgumentException exception) {
            return null;
        }
        if (!file.isFile()) return null;
        try (DataInputStream input = new DataInputStream(
                new BufferedInputStream(new FileInputStream(file)))) {
            String etag = input.readUTF();
            int byteCount = input.readInt();
            if (byteCount <= 0 || byteCount > MAX_AVATAR_BYTES) return null;
            byte[] bytes = new byte[byteCount];
            input.readFully(bytes);
            return new CachedAvatar(etag, bytes);
        } catch (IOException exception) {
            return null;
        }
    }

    public synchronized void store(
            String viewerAccountId,
            String peerUserId,
            String etag,
            byte[] imageBytes,
            long expectedGeneration) throws IOException {
        String key = key(viewerAccountId, peerUserId);
        if (generations.getOrDefault(key, 0L) != expectedGeneration) return;
        if (etag == null || etag.isBlank() || imageBytes == null
                || imageBytes.length == 0 || imageBytes.length > MAX_AVATAR_BYTES) {
            throw new IOException("Avatar response is invalid.");
        }
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Avatar cache directory could not be created.");
        }
        File target = cacheFile(viewerAccountId, peerUserId);
        File temporary = new File(directory, target.getName() + ".tmp");
        try {
            try (DataOutputStream output = new DataOutputStream(
                    new BufferedOutputStream(new FileOutputStream(temporary)))) {
                output.writeUTF(etag);
                output.writeInt(imageBytes.length);
                output.write(imageBytes);
                output.flush();
            }
            try {
                Files.move(temporary.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            if (temporary.exists()) temporary.delete();
        }
    }

    public synchronized void clear(String viewerAccountId, String peerUserId) {
        String key;
        File file;
        try {
            key = key(viewerAccountId, peerUserId);
            file = cacheFile(viewerAccountId, peerUserId);
        } catch (IllegalArgumentException exception) {
            return;
        }
        generations.put(key, generations.getOrDefault(key, 0L) + 1L);
        delete(file);
        delete(new File(directory, file.getName() + ".tmp"));
    }

    public synchronized void clearViewer(String viewerAccountId) {
        String viewer;
        try {
            viewer = UUID.fromString(viewerAccountId).toString();
        } catch (IllegalArgumentException exception) {
            return;
        }
        String prefix = viewer + "_";
        for (Map.Entry<String, Long> entry : generations.entrySet()) {
            if (entry.getKey().startsWith(prefix)) entry.setValue(entry.getValue() + 1L);
        }
        File[] files = directory.listFiles((parent, name) -> name.startsWith(prefix));
        if (files == null) return;
        for (File file : files) delete(file);
    }

    private File cacheFile(String viewerAccountId, String peerUserId) {
        return new File(directory, key(viewerAccountId, peerUserId) + ".bin");
    }

    private static String key(String viewerAccountId, String peerUserId) {
        String viewer = UUID.fromString(viewerAccountId).toString();
        String peer = UUID.fromString(peerUserId).toString();
        return viewer + "_" + peer;
    }

    private static void delete(File file) {
        if (file.exists()) file.delete();
    }

    public static final class CachedAvatar {
        public final String etag;
        public final byte[] imageBytes;

        private CachedAvatar(String etag, byte[] imageBytes) {
            this.etag = etag;
            this.imageBytes = imageBytes;
        }
    }
}
