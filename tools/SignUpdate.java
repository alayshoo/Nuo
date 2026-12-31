import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Writes the signed description of a release that Nuo's own updaters read
 * (CI runs it, see .github/workflows): which version it is, and each file's
 * name, size and SHA-256. Signed with the key the APK is signed with, from the
 * same NUO_* variables, so a file swapped on GitHub isn't installed.
 *
 *   java tools/SignUpdate.java out.json product version build kind=file...
 */
public class SignUpdate {
    public static void main(String[] args) throws Exception {
        if (args.length < 5) throw new IllegalArgumentException("out.json product version build kind=file...");
        StringBuilder files = new StringBuilder();
        for (int i = 4; i < args.length; i++) {
            String[] f = args[i].split("=", 2);
            Path path = Path.of(f[1]);
            byte[] sha = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path));
            if (!files.isEmpty()) files.append(',');
            files.append("\"%s\":{\"name\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}".formatted(
                plain(f[0]), plain(path.getFileName().toString()), Files.size(path), HexFormat.of().formatHex(sha)));
        }
        byte[] manifest = "{\"product\":\"%s\",\"version\":\"%s\",\"build\":%d,\"files\":{%s}}"
            .formatted(plain(args[1]), plain(args[2]), Long.parseLong(args[3]), files).getBytes(StandardCharsets.UTF_8);

        Signature sign = Signature.getInstance("SHA256withRSA");
        sign.initSign(key());
        sign.update(manifest);
        Base64.Encoder b64 = Base64.getEncoder();
        Files.writeString(Path.of(args[0]),
            "{\"manifest\":\"%s\",\"signature\":\"%s\"}\n".formatted(b64.encodeToString(manifest), b64.encodeToString(sign.sign())));
        System.out.println(new String(manifest, StandardCharsets.UTF_8));
    }

    private static PrivateKey key() throws Exception {
        char[] store = env("NUO_KEYSTORE_PASSWORD", null).toCharArray();
        KeyStore keys;
        try (InputStream in = Files.newInputStream(Path.of(env("NUO_KEYSTORE", null)))) {
            keys = KeyStore.getInstance("JKS"); // Reads PKCS12 files too.
            keys.load(in, store);
        }
        char[] password = env("NUO_KEY_PASSWORD", new String(store)).toCharArray();
        return (PrivateKey) keys.getKey(env("NUO_KEY_ALIAS", "nuo"), password);
    }

    /** A secret that isn't set arrives empty. */
    private static String env(String name, String otherwise) {
        String v = System.getenv(name);
        if (v != null && !v.isBlank()) return v;
        if (otherwise == null) throw new IllegalStateException(name + " isn't set");
        return otherwise;
    }

    /** Nothing here needs escaping in JSON; anything that would is a mistake. */
    private static String plain(String s) {
        if (!s.matches("[A-Za-z0-9._-]+")) throw new IllegalArgumentException(s);
        return s;
    }
}
