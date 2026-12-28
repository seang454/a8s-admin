package co.istad.workspace.application.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * AES-256-GCM for the settings of the users' apps. There is no built-in key, because this code is public:
 * without a configured one, a random key is made on first use and kept in the key file. Whoever moves the
 * database to another machine must move that key too, and several instances must be given the same one.
 */
@Component
@Slf4j
public class SettingsEncryptor {

    private static final String PREFIX = "v1:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final String configuredKey;
    private final Path keyFile;
    private final SecureRandom random = new SecureRandom();
    private volatile SecretKeySpec key;

    public SettingsEncryptor(
            @Value("${a8s.project-settings.encryption-key:${PROJECT_SETTINGS_ENCRYPTION_KEY:}}") String configuredKey,
            @Value("${a8s.project-settings.key-file:${user.home}/.a8s/project-settings.key}") Path keyFile
    ) {
        this.configuredKey = configuredKey;
        this.keyFile = keyFile;
    }

    /** @param owner what the text belongs to. It can only be decrypted for the same owner. */
    public String encrypt(String text, String owner) throws GeneralSecurityException, IOException {
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, iv, owner).doFinal(text.getBytes(StandardCharsets.UTF_8));
        return PREFIX + Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted).array());
    }

    public String decrypt(String stored, String owner) throws GeneralSecurityException, IOException {
        if (!stored.startsWith(PREFIX)) {
            throw new GeneralSecurityException("Unknown format of encrypted settings.");
        }
        ByteBuffer bytes = ByteBuffer.wrap(Base64.getDecoder().decode(stored.substring(PREFIX.length())));
        byte[] iv = new byte[IV_BYTES];
        bytes.get(iv);
        byte[] encrypted = new byte[bytes.remaining()];
        bytes.get(encrypted);
        return new String(cipher(Cipher.DECRYPT_MODE, iv, owner).doFinal(encrypted), StandardCharsets.UTF_8);
    }

    private Cipher cipher(int mode, byte[] iv, String owner) throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key(), new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(owner.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private SecretKeySpec key() throws GeneralSecurityException, IOException {
        if (key == null) {
            String text = configuredKey != null && !configuredKey.isBlank() ? configuredKey.trim() : readOrCreateKeyFile();
            key = new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)), "AES");
        }
        return key;
    }

    private String readOrCreateKeyFile() throws IOException {
        if (!Files.exists(keyFile)) {
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            Files.createDirectories(keyFile.toAbsolutePath().getParent());
            try {
                Files.writeString(keyFile, Base64.getEncoder().encodeToString(bytes), StandardOpenOption.CREATE_NEW);
                log.info("Created the key for saved project settings in {}. Keep a copy of this file.", keyFile);
            } catch (FileAlreadyExistsException ex) {
                // Another instance was first. Its key is the one to use.
            }
        }
        String text = Files.readString(keyFile).trim();
        if (text.isEmpty()) {
            throw new IOException("The key file " + keyFile + " is empty.");
        }
        return text;
    }
}
