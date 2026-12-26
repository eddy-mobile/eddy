package app.eddy;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import javax.security.auth.x500.X500Principal;

/**
 * The user's APK signing key.
 *
 * Generated once inside the Android Keystore (StrongBox if available, otherwise TEE).
 * The private key material is non-exportable: only signing operations can be requested,
 * and they are executed by the secure hardware. It never leaves the device.
 */
public final class UserKey {

    public static final String ALIAS = "eddy-user-signing-key";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";

    public final PrivateKey privateKey;
    public final X509Certificate certificate;

    private UserKey(PrivateKey privateKey, X509Certificate certificate) {
        this.privateKey = privateKey;
        this.certificate = certificate;
    }

    public List<X509Certificate> certificateChain() {
        return Collections.singletonList(certificate);
    }

    public static boolean exists() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        return ks.containsAlias(ALIAS);
    }

    /** Loads the key, generating it on first use. */
    public static UserKey loadOrCreate(Context ctx, Log log) throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (!ks.containsAlias(ALIAS)) {
            generate(ctx, log);
            ks.load(null);
        }
        KeyStore.PrivateKeyEntry entry =
                (KeyStore.PrivateKeyEntry) ks.getEntry(ALIAS, null);
        return new UserKey(entry.getPrivateKey(), (X509Certificate) entry.getCertificate());
    }

    private static void generate(Context ctx, Log log) throws Exception {
        boolean hasStrongBox = Build.VERSION.SDK_INT >= 28
                && ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE);
        if (hasStrongBox) {
            try {
                doGenerate(true);
                log.i("User key generated in StrongBox");
                return;
            } catch (StrongBoxUnavailableException e) {
                log.i("StrongBox not available, using the TEE: " + e);
            }
        }
        doGenerate(false);
        log.i("User key generated in the Android Keystore (strongbox=false)");
    }

    private static void doGenerate(boolean strongBox) throws Exception {
        Calendar start = Calendar.getInstance();
        start.add(Calendar.DAY_OF_YEAR, -1);
        Calendar end = Calendar.getInstance();
        end.add(Calendar.YEAR, 50);

        KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(
                ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                // P-256 ECDSA: supported by APK signature schemes v1/v2/v3 and by StrongBox.
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512,
                        KeyProperties.DIGEST_NONE)
                // The key must be usable in the background to apply updates unattended.
                .setUserAuthenticationRequired(false)
                .setCertificateSubject(new X500Principal(
                        "CN=Eddy device key, OU=" + Build.MODEL + ", O=User"))
                .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
                .setCertificateNotBefore(start.getTime())
                .setCertificateNotAfter(end.getTime())
                .setKeyValidityStart(start.getTime());
        if (strongBox) {
            spec.setIsStrongBoxBacked(true);
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE);
        kpg.initialize(spec.build());
        kpg.generateKeyPair();
    }

    /**
     * Key facts in display order: alias, algorithm, storage, exportable, subject, fingerprint, created.
     * Values are raw (the UI labels and formats them).
     */
    public java.util.LinkedHashMap<String, Object> details() throws Exception {
        KeyFactory kf = KeyFactory.getInstance(privateKey.getAlgorithm(), ANDROID_KEYSTORE);
        KeyInfo info = kf.getKeySpec(privateKey, KeyInfo.class);
        java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("alias", ALIAS);
        m.put("algorithm", privateKey.getAlgorithm() + " " + info.getKeySize() + " bit");
        m.put("storage", securityLevel(info));
        m.put("exportable", privateKey.getEncoded() != null);
        m.put("subject", certificate.getSubjectX500Principal().getName());
        m.put("fingerprint", sha256(certificate.getEncoded()));
        m.put("created", new Date(certificate.getNotBefore().getTime() + 86400000L));
        return m;
    }

    private static String securityLevel(KeyInfo info) {
        if (Build.VERSION.SDK_INT >= 31) {
            switch (info.getSecurityLevel()) {
                case KeyProperties.SECURITY_LEVEL_STRONGBOX: return "STRONGBOX";
                case KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT: return "TEE";
                case KeyProperties.SECURITY_LEVEL_SOFTWARE: return "SOFTWARE";
                default: return "UNKNOWN(" + info.getSecurityLevel() + ")";
            }
        }
        return info.isInsideSecureHardware() ? "secure hardware" : "software";
    }

    /** Human readable description of where the key lives and whether it can be exported. */
    public String describe() throws Exception {
        KeyFactory kf = KeyFactory.getInstance(privateKey.getAlgorithm(), ANDROID_KEYSTORE);
        KeyInfo info = kf.getKeySpec(privateKey, KeyInfo.class);
        String level;
        if (Build.VERSION.SDK_INT >= 31) {
            switch (info.getSecurityLevel()) {
                case KeyProperties.SECURITY_LEVEL_STRONGBOX: level = "STRONGBOX"; break;
                case KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT: level = "TEE"; break;
                case KeyProperties.SECURITY_LEVEL_SOFTWARE: level = "SOFTWARE"; break;
                case KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE: level = "UNKNOWN_SECURE"; break;
                default: level = "UNKNOWN(" + info.getSecurityLevel() + ")";
            }
        } else {
            level = info.isInsideSecureHardware() ? "secure hardware" : "software";
        }
        byte[] encoded = privateKey.getEncoded();
        return "alias=" + ALIAS
                + "\nalgorithm=" + privateKey.getAlgorithm() + " " + info.getKeySize() + " bit"
                + "\nsecurityLevel=" + level
                + "\nprivate key exportable=" + (encoded != null)
                + "\ncert subject=" + certificate.getSubjectX500Principal().getName()
                + "\ncert SHA-256=" + sha256(certificate.getEncoded())
                + "\ncreated=" + new Date(certificate.getNotBefore().getTime() + 86400000L);
    }

    public String certSha256() throws Exception {
        return sha256(certificate.getEncoded());
    }

    static String sha256(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < d.length; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format("%02X", d[i]));
        }
        return sb.toString();
    }
}
