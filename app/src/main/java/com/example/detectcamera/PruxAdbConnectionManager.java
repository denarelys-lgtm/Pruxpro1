package com.example.detectcamera;

import android.content.Context;
import android.os.Build;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.security.crypto.EncryptedFile;
import androidx.security.crypto.MasterKey;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Date;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;

/**
 * Owns Prux's ADB identity.
 *
 * <p><b>Objetivo:</b> emparejar una vez, funcionar de por vida. La identidad
 * RSA nunca se regenera automáticamente. El usuario solo re-empareja si él lo
 * decide mediante {@link #forceResetIdentity(Context)}.
 *
 * <p><b>Correcciones aplicadas:</b>
 * <ul>
 *   <li>Registro del BouncyCastle completo bajo el nombre "BC" para evitar el
 *       proveedor recortado de Android que no soporta {@code SHA256withRSA}.</li>
 *   <li>Fallback automático a provider por defecto si "BC" falla.</li>
 *   <li>Cache del error de identidad para evitar reintentos masivos en bucle.</li>
 *   <li>Certificado con validez de 100 años (ADB no valida expiración).</li>
 *   <li>Zeroización de material sensible en memoria.</li>
 *   <li>Persistencia atómica con temp + rename + verificación.</li>
 * </ul>
 */
public final class PruxAdbConnectionManager extends AbsAdbConnectionManager {

    private static final String TAG = "PruxAdb";

    // ---- Archivos ----
    private static final String CERT_FILE      = "prux_adb_cert.pem";
    private static final String KEY_FILE       = "prux_adb_private.key";
    private static final String CERT_TEMP_FILE = "prux_adb_cert.pem.tmp";

    // ---- Criptografía ----
    private static final String BC_PROVIDER_NAME = "BC";
    private static final String CERT_ALGORITHM   = "SHA256withRSA";
    private static final String KEY_ALGORITHM    = "RSA";
    private static final int    KEY_SIZE_BITS    = 2048;

    /** 100 años. El daemon ADB no valida expiración, así que es funcionalmente eterno. */
    private static final long VALIDITY_MS = 100L * 365L * 24L * 60L * 60L * 1000L;

    // ---- Identidad ----
    private static final String DEVICE_NAME  = "Prux";
    private static final String CERT_SUBJECT = "CN=Prux";

    // ---- PEM ----
    private static final int PEM_LINE_WIDTH = 64;

    // ---- Misc ----
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private static volatile PruxAdbConnectionManager instance;
    private static volatile AdbIdentityException lastFailure;

    // ---------------------------------------------------------------------
    // Registro de BouncyCastle completo (reemplaza el recortado de Android)
    // ---------------------------------------------------------------------

    static {
        try {
            // Android 9+ bloquea el BC del sistema. Intentamos reemplazarlo
            // por el BouncyCastle completo (bcprov + bcpkix) que incluye la app.
            Security.removeProvider(BC_PROVIDER_NAME);
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo remover BC del sistema (normal en Android 9+)", t);
        }
        try {
            if (Security.getProvider(BC_PROVIDER_NAME) == null) {
                Security.addProvider(new BouncyCastleProvider());
                Log.i(TAG, "BouncyCastle completo registrado como \"" + BC_PROVIDER_NAME + "\"");
            }
        } catch (Throwable t) {
            Log.e(TAG, "No se pudo registrar BouncyCastle completo", t);
        }
    }

    // ---------------------------------------------------------------------
    // Excepción de dominio
    // ---------------------------------------------------------------------

    public static final class AdbIdentityException extends Exception {
        public AdbIdentityException(@NonNull String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    // ---------------------------------------------------------------------
    // Singleton con cache de error
    // ---------------------------------------------------------------------

    public static PruxAdbConnectionManager getInstance(@NonNull Context context)
            throws AdbIdentityException {

        PruxAdbConnectionManager local = instance;
        if (local != null) return local;

        synchronized (PruxAdbConnectionManager.class) {
            local = instance;
            if (local != null) return local;

            // Si ya falló antes, no reintentar hasta reset explícito.
            // Esto evita el "Long monitor contention" por reintentos masivos.
            AdbIdentityException cached = lastFailure;
            if (cached != null) throw cached;

            try {
                local = new PruxAdbConnectionManager(context.getApplicationContext());
                instance = local;
                lastFailure = null;
                return local;
            } catch (AdbIdentityException e) {
                lastFailure = e;
                throw e;
            }
        }
    }

    /**
     * Borra la identidad persistida. Destruye el pairing.
     * Solo debe invocarse con consentimiento explícito del usuario.
     */
    public static synchronized void forceResetIdentity(@NonNull Context context) {
        Context app = context.getApplicationContext();
        File dir = app.getFilesDir();
        deleteQuietly(new File(dir, KEY_FILE));
        deleteQuietly(new File(dir, CERT_FILE));
        deleteQuietly(new File(dir, CERT_TEMP_FILE));
        resetInstance();
        lastFailure = null;
        Log.w(TAG, "Identidad ADB eliminada. Se requiere re-emparejamiento.");
    }

    public static synchronized void resetInstance() {
        PruxAdbConnectionManager local = instance;
        if (local != null) {
            try {
                local.close();
            } catch (IOException e) {
                Log.w(TAG, "Error cerrando la conexión ADB", e);
            }
            instance = null;
        }
        lastFailure = null;
    }

    // ---------------------------------------------------------------------
    // Constructor
    // ---------------------------------------------------------------------

    private PruxAdbConnectionManager(@NonNull Context context) throws AdbIdentityException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            throw new AdbIdentityException(
                    "Prux requiere Android 6.0+ para proteger la clave ADB.", null);
        }

        try {
            setApi(Build.VERSION.SDK_INT);
        } catch (Throwable t) {
            throw new AdbIdentityException("No se pudo inicializar ADB.", t);
        }

        File dir      = context.getFilesDir();
        File certFile = new File(dir, CERT_FILE);
        File keyFile  = new File(dir, KEY_FILE);

        boolean certExists = certFile.isFile();
        boolean keyExists  = keyFile.isFile();

        PrivateKey  pk;
        Certificate ct;

        if (certExists && keyExists) {
            try {
                pk = readPrivateKey(context);
                ct = readCertificate(context);
                if (pk == null || ct == null) {
                    throw new IOException("Archivos presentes pero ilegibles.");
                }
                validateIdentity(pk, ct, /* warnOnExpiry = */ true);
            } catch (Exception e) {
                throw new AdbIdentityException(
                        "La identidad ADB está corrupta o el Keystore ya no la descifra. " +
                        "Se requiere re-emparejar (forceResetIdentity).", e);
            }
        } else if (certExists || keyExists) {
            throw new AdbIdentityException(
                    "Identidad ADB incompleta (falta certificado o clave). " +
                    "Se requiere re-emparejar (forceResetIdentity).", null);
        } else {
            try {
                KeyPair pair = generateKeyPair();
                pk = pair.getPrivate();
                ct = createCertificate(pair.getPublic(), pk);
                validateIdentity(pk, ct, /* warnOnExpiry = */ false);
                persistNewIdentity(context, pk, ct);
            } catch (Exception e) {
                throw new AdbIdentityException(
                        "No se pudo generar la identidad ADB inicial.", e);
            }
        }

        this.privateKey  = pk;
        this.certificate = ct;
        Log.i(TAG, "Identidad ADB lista (" + KEY_SIZE_BITS + "-bit RSA).");
    }

    // ---------------------------------------------------------------------
    // Contrato de AbsAdbConnectionManager
    // ---------------------------------------------------------------------

    @NonNull @Override protected PrivateKey  getPrivateKey()  { return privateKey; }
    @NonNull @Override protected Certificate getCertificate() { return certificate; }
    @NonNull @Override protected String      getDeviceName()  { return DEVICE_NAME; }

    @Override
    public void close() throws IOException {
        disconnect();
    }

    // ---------------------------------------------------------------------
    // Generación y validación
    // ---------------------------------------------------------------------

    @NonNull
    private static KeyPair generateKeyPair() throws GeneralSecurityException {
        KeyPairGenerator gen = KeyPairGenerator.getInstance(KEY_ALGORITHM);
        gen.initialize(KEY_SIZE_BITS, SECURE_RANDOM);
        return gen.generateKeyPair();
    }

    @NonNull
    private static Certificate createCertificate(@NonNull PublicKey pub,
                                                 @NonNull PrivateKey priv)
            throws GeneralSecurityException {

        long now = System.currentTimeMillis();
        Date notBefore = new Date(now - 60_000L);
        Date notAfter  = new Date(now + VALIDITY_MS);

        X500Name subject = new X500Name(CERT_SUBJECT);
        BigInteger serial = new BigInteger(160, SECURE_RANDOM);

        try {
            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    subject, serial, notBefore, notAfter, subject, pub);

            JcaX509ExtensionUtils ext = new JcaX509ExtensionUtils();
            builder.addExtension(
                    Extension.subjectKeyIdentifier, false,
                    ext.createSubjectKeyIdentifier(pub));

            ContentSigner signer = buildContentSigner(priv);
            return convertCertificate(builder.build(signer));
        } catch (GeneralSecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new GeneralSecurityException("Error creando certificado X.509", e);
        }
    }

    /**
     * Construye el {@link ContentSigner} intentando primero con el BC completo
     * registrado por la app. Si por alguna razón falla, reintenta sin forzar
     * provider (usa el default de Android, que sí tiene {@code SHA256withRSA}
     * desde API 1).
     */
    @NonNull
    private static ContentSigner buildContentSigner(@NonNull PrivateKey priv)
            throws Exception {
        try {
            return new JcaContentSignerBuilder(CERT_ALGORITHM)
                    .setProvider(BC_PROVIDER_NAME)
                    .build(priv);
        } catch (Exception e) {
            Log.w(TAG, "Firma con BC falló, usando provider por defecto de Android", e);
            return new JcaContentSignerBuilder(CERT_ALGORITHM)
                    .build(priv);
        }
    }

    @NonNull
    private static Certificate convertCertificate(
            @NonNull org.bouncycastle.cert.X509CertificateHolder holder)
            throws Exception {
        try {
            return new JcaX509CertificateConverter()
                    .setProvider(BC_PROVIDER_NAME)
                    .getCertificate(holder);
        } catch (Exception e) {
            Log.w(TAG, "Conversión con BC falló, usando provider por defecto", e);
            return new JcaX509CertificateConverter()
                    .getCertificate(holder);
        }
    }

    /**
     * Valida que la clave privada corresponde al certificado y que ambos son
     * utilizables para ADB.
     *
     * <p><b>Nota crítica:</b> la expiración del certificado NO es un error.
     * El daemon ADB solo hace challenge-response con la pubkey; nunca comprueba
     * {@code notAfter}. La expiración se registra como warning para diagnóstico,
     * pero jamás bloquea la carga.
     */
    private static void validateIdentity(@NonNull PrivateKey priv,
                                         @NonNull Certificate cert,
                                         boolean warnOnExpiry) throws Exception {

        if (!(cert instanceof X509Certificate)) {
            throw new SecurityException("El certificado ADB no es X.509.");
        }
        X509Certificate x509 = (X509Certificate) cert;

        x509.verify(x509.getPublicKey());

        if (!"RSA".equalsIgnoreCase(x509.getPublicKey().getAlgorithm())) {
            throw new SecurityException("El certificado no usa RSA.");
        }
        if (!"RSA".equalsIgnoreCase(priv.getAlgorithm())) {
            throw new SecurityException("La clave privada no usa RSA.");
        }

        byte[] challenge = new byte[64];
        SECURE_RANDOM.nextBytes(challenge);

        Signature signer = createSignature();
        signer.initSign(priv);
        signer.update(challenge);
        byte[] signed = signer.sign();

        Signature verifier = createSignature();
        verifier.initVerify(x509.getPublicKey());
        verifier.update(challenge);
        if (!verifier.verify(signed)) {
            throw new SecurityException(
                    "La clave privada no corresponde al certificado ADB.");
        }

        if (warnOnExpiry) {
            try {
                x509.checkValidity();
            } catch (CertificateExpiredException | CertificateNotYetValidException e) {
                Log.w(TAG, "Certificado ADB fuera de ventana de validez " +
                        "(funcional igualmente para ADB).", e);
            }
        }
    }

    @NonNull
    private static Signature createSignature() throws GeneralSecurityException {
        try {
            return Signature.getInstance(CERT_ALGORITHM, BC_PROVIDER_NAME);
        } catch (Exception e) {
            Log.w(TAG, "Signature con BC falló, usando provider por defecto", e);
            return Signature.getInstance(CERT_ALGORITHM);
        }
    }

    // ---------------------------------------------------------------------
    // Persistencia atómica
    // ---------------------------------------------------------------------

    private static void persistNewIdentity(@NonNull Context ctx,
                                           @NonNull PrivateKey priv,
                                           @NonNull Certificate cert) throws Exception {

        File dir       = ctx.getFilesDir();
        File certFinal = new File(dir, CERT_FILE);
        File keyFinal  = new File(dir, KEY_FILE);
        File certTemp  = new File(dir, CERT_TEMP_FILE);

        if (certFinal.exists() || keyFinal.exists()) {
            throw new IOException(
                    "Ya existe una identidad ADB. Se cancela la generación para protegerla.");
        }

        deleteIfExists(certTemp);

        try {
            writeCertificate(certTemp, cert);
            writePrivateKey(ctx, priv);

            PrivateKey verificationKey = readPrivateKey(ctx);
            if (verificationKey == null) {
                throw new SecurityException("No se pudo releer la clave privada recién escrita.");
            }
            validateIdentity(verificationKey, cert, /* warnOnExpiry = */ false);

            moveNewFile(certTemp, certFinal);

        } catch (Exception e) {
            deleteQuietly(certTemp);
            if (!certFinal.exists()) {
                deleteQuietly(keyFinal);
            }
            throw e;
        }
    }

    // ---------------------------------------------------------------------
    // I/O del certificado (PEM público)
    // ---------------------------------------------------------------------

    @Nullable
    private static Certificate readCertificate(@NonNull Context ctx) throws Exception {
        File f = new File(ctx.getFilesDir(), CERT_FILE);
        if (!f.isFile()) return null;

        try (InputStream in = new FileInputStream(f)) {
            return CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    private static void writeCertificate(@NonNull File file,
                                         @NonNull Certificate cert)
            throws IOException, CertificateEncodingException {

        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write("-----BEGIN CERTIFICATE-----\n".getBytes(StandardCharsets.US_ASCII));
            out.write(pemEncode(cert.getEncoded()));
            out.write("-----END CERTIFICATE-----\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            out.getFD().sync();
        }
    }

    @NonNull
    private static byte[] pemEncode(@NonNull byte[] der) {
        String b64 = Base64.encodeToString(der, Base64.NO_WRAP);
        StringBuilder sb = new StringBuilder(b64.length() + b64.length() / PEM_LINE_WIDTH + 2);
        for (int i = 0; i < b64.length(); i += PEM_LINE_WIDTH) {
            sb.append(b64, i, Math.min(i + PEM_LINE_WIDTH, b64.length())).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    // ---------------------------------------------------------------------
    // I/O de la clave privada (Keystore-backed, AES-256-GCM)
    // ---------------------------------------------------------------------

    @Nullable
    private static PrivateKey readPrivateKey(@NonNull Context ctx) throws Exception {
        File f = new File(ctx.getFilesDir(), KEY_FILE);
        if (!f.isFile()) return null;

        byte[] encoded;
        try (InputStream in = openEncrypted(ctx, KEY_FILE).openFileInput()) {
            encoded = readAll(in);
        }

        if (encoded.length < 2 || encoded[0] != 0x30) {
            Arrays.fill(encoded, (byte) 0);
            throw new InvalidKeySpecException("PKCS#8 DER inválido");
        }

        try {
            return KeyFactory.getInstance(KEY_ALGORITHM)
                    .generatePrivate(new PKCS8EncodedKeySpec(encoded));
        } finally {
            Arrays.fill(encoded, (byte) 0);
        }
    }

    private static void writePrivateKey(@NonNull Context ctx, @NonNull PrivateKey key)
            throws Exception {
        byte[] encoded = key.getEncoded();
        if (encoded == null || encoded.length == 0) {
            throw new SecurityException("No se pudo exportar la clave privada RSA.");
        }
        try (OutputStream out = openEncrypted(ctx, KEY_FILE).openFileOutput()) {
            out.write(encoded);
            out.flush();
        } finally {
            Arrays.fill(encoded, (byte) 0);
        }
    }

    @NonNull
    private static EncryptedFile openEncrypted(@NonNull Context ctx,
                                               @NonNull String fileName) throws Exception {
        MasterKey masterKey = new MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build();

        return new EncryptedFile.Builder(
                ctx,
                new File(ctx.getFilesDir(), fileName),
                masterKey,
                EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB)
                .build();
    }

    // ---------------------------------------------------------------------
    // Utilidades de ficheros y streams
    // ---------------------------------------------------------------------

    @NonNull
    private static byte[] readAll(@NonNull InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void moveNewFile(@NonNull File src, @NonNull File dst) throws IOException {
        if (!src.isFile()) {
            throw new IOException("No existe el archivo temporal: " + src.getName());
        }
        if (dst.exists()) {
            throw new IOException("Se protege el archivo existente: " + dst.getName());
        }
        if (!src.renameTo(dst)) {
            throw new IOException("No se pudo publicar el archivo: " + dst.getName());
        }
    }

    private static void deleteIfExists(@NonNull File f) throws IOException {
        if (f.exists() && !f.delete()) {
            throw new IOException("No se pudo limpiar: " + f.getName());
        }
    }

    private static void deleteQuietly(@NonNull File f) {
        if (f.exists() && !f.delete()) {
            Log.w(TAG, "No se pudo borrar: " + f.getName());
        }
    }
}
