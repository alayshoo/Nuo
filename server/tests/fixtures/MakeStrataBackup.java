// Encrypts a JSON file exactly like Strata-V2's BackupManager.export, to make
// test fixtures for the importer: "STRATA1" | salt(16) | iv(12) | AES-256-GCM(json),
// key from PBKDF2WithHmacSHA256, 310 000 iterations. Run under a UTF-8 locale, or the
// JVM reads a non-ASCII passphrase argument as "?" and encrypts with that.
//
//   LC_ALL=C.UTF-8 java MakeStrataBackup.java strata-backup.json "passphrase" strata-backup.bin
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

public class MakeStrataBackup {
    public static void main(String[] args) throws Exception {
        byte[] plain = Files.readAllBytes(Path.of(args[0]));
        char[] passphrase = args[1].toCharArray();
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        PBEKeySpec spec = new PBEKeySpec(passphrase, salt, 310_000, 256);
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        byte[] sealed = cipher.doFinal(plain);
        try (var out = Files.newOutputStream(Path.of(args[2]))) {
            out.write("STRATA1".getBytes());
            out.write(salt);
            out.write(cipher.getIV());
            out.write(sealed);
        }
    }
}
