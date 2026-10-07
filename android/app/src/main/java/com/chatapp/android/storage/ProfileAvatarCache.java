package com.chatapp.android.storage;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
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

/** Private, versioned cache for the authenticated user's profile avatar. */
public final class ProfileAvatarCache {
    private static final int MAX_AVATAR_BYTES = 5 * 1024 * 1024;
    private final File directory;
    private final Map<String, Long> accountGenerations = new HashMap<>();

    public ProfileAvatarCache(Context context) {
        if (context == null) throw new IllegalArgumentException("context is required.");
        directory = new File(context.getApplicationContext().getFilesDir(), "profile-avatars");
    }

    public synchronized long generationForAccount(String accountId) {
        String account = canonicalAccountId(accountId);
        return accountGenerations.getOrDefault(account, 0L);
    }

    public synchronized Bitmap load(String accountId, String avatarVersion) {
        File file;
        try {
            file = cacheFile(accountId);
        } catch (IllegalArgumentException exception) {
            return null;
        }
        if (!file.isFile()) return null;
        try (DataInputStream input = new DataInputStream(
                new BufferedInputStream(new FileInputStream(file)))) {
            if (!version(avatarVersion).equals(input.readUTF())) return null;
            int byteCount = input.readInt();
            if (byteCount <= 0 || byteCount > MAX_AVATAR_BYTES) return null;
            byte[] bytes = new byte[byteCount];
            input.readFully(bytes);
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (IOException exception) {
            return null;
        }
    }

    public synchronized void store(
            String accountId, String avatarVersion, byte[] imageBytes, long expectedGeneration) throws IOException {
        String account = canonicalAccountId(accountId);
        if (accountGenerations.getOrDefault(account, 0L) != expectedGeneration) return;
        if (imageBytes == null || imageBytes.length == 0 || imageBytes.length > MAX_AVATAR_BYTES) {
            throw new IOException("Avatar image size is invalid.");
        }
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Avatar cache directory could not be created.");
        }
        File target = cacheFile(accountId);
        File temporary = new File(directory, target.getName() + ".tmp");
        try {
            try (DataOutputStream output = new DataOutputStream(
                    new BufferedOutputStream(new FileOutputStream(temporary)))) {
                output.writeUTF(version(avatarVersion));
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

    public void storeBitmap(
            String accountId, String avatarVersion, Bitmap bitmap, long expectedGeneration) throws IOException {
        if (bitmap == null || bitmap.isRecycled()) throw new IOException("Avatar bitmap is unavailable.");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)) {
            throw new IOException("Avatar image could not be encoded.");
        }
        store(accountId, avatarVersion, output.toByteArray(), expectedGeneration);
    }

    public synchronized boolean clear(String accountId) {
        try {
            String canonicalAccount = canonicalAccountId(accountId);
            accountGenerations.put(canonicalAccount,
                    accountGenerations.getOrDefault(canonicalAccount, 0L) + 1L);
            File file = cacheFile(accountId);
            if (file.exists() && !file.delete()) return false;
            File temporary = new File(directory, file.getName() + ".tmp");
            if (temporary.exists() && !temporary.delete()) return false;
            return !file.exists() && !temporary.exists();
        } catch (IllegalArgumentException ignored) {
            // An invalid ID cannot refer to a cache file.
            return true;
        }
    }

    private File cacheFile(String accountId) {
        UUID account = UUID.fromString(canonicalAccountId(accountId));
        return new File(directory, "profile-avatar-" + account + ".bin");
    }

    private static String canonicalAccountId(String accountId) {
        return UUID.fromString(accountId).toString();
    }

    private static String version(String value) {
        return value == null ? "" : value;
    }
}
