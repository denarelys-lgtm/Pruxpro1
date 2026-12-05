
package com.example.detectcamera;

import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.security.crypto.EncryptedFile;
import androidx.security.crypto.MasterKey;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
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
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Date;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;

public final class PruxAdbConnectionManager
        extends AbsAdbConnectionManager {

    private static final String CERT_FILE =
            "prux_adb_cert.pem";

    private static final String KEY_FILE =
            "prux_adb_private.key";

    private static final String CERT_TEMP_FILE =
            "prux_adb_cert.pem.tmp";

    private static final String CERT_ALGORITHM =
            "SHA512withRSA";

    private static final String KEY_ALGORITHM =
            "RSA";

    private static final int KEY_SIZE_BITS = 2048;

    private static final long VALIDITY_MS =
            3650L * 24L * 60L * 60L * 1000L;

    private static final String DEVICE_NAME = "Prux";

    private static final String CERT_SUBJECT =
            "CN=Prux";

    private static final Base64.Encoder PEM_ENCODER =
            Base64.getMimeEncoder(64, new byte[]{'\n'});

    private static final SecureRandom SECURE_RANDOM =
            new SecureRandom();

    private static volatile PruxAdbConnectionManager instance;

    private final PrivateKey privateKey;

    private final Certificate certificate;

    public static PruxAdbConnectionManager getInstance(
            @NonNull Context context) throws Exception {

        if (instance == null) {
            synchronized (PruxAdbConnectionManager.class) {
                if (instance == null) {
                    Context appContext =
                            context.getApplicationContext();

                    PruxAdbConnectionManager created =
                            new PruxAdbConnectionManager(appContext);

                    instance = created;
                }
            }
        }

        return instance;
    }

    private PruxAdbConnectionManager(Context context)
            throws Exception {

        setApi(Build.VERSION.SDK_INT);

        File certFile =
                new File(context.getFilesDir(), CERT_FILE);

        File keyFile =
                new File(context.getFilesDir(), KEY_FILE);

        boolean certExists = certFile.isFile();
        boolean keyExists = keyFile.isFile();

        PrivateKey loadedPrivateKey;
        Certificate loadedCertificate;

        if (certExists && keyExists) {

            loadedPrivateKey = readPrivateKey(context);
            loadedCertificate = readCertificate(context);

            if (loadedPrivateKey == null ||
                    loadedCertificate == null) {
                throw new IOException(
                        "No se pudo recuperar la identidad ADB de PRUX."
                );
            }

            validateIdentity(
                    loadedPrivateKey,
                    loadedCertificate
            );

        } else if (certExists || keyExists) {

            throw new IOException(
                    "La identidad ADB de PRUX está incompleta. " +
                    "Falta el certificado o la clave privada. " +
                    "No se generará una identidad nueva automáticamente."
            );

        } else {

            KeyPair pair = generateKeyPair();

            loadedPrivateKey = pair.getPrivate();

            loadedCertificate = createCertificate(
                    pair.getPublic(),
                    loadedPrivateKey
            );

            validateIdentity(
                    loadedPrivateKey,
                    loadedCertificate
            );

            persistNewIdentity(
                    context,
                    loadedPrivateKey,
                    loadedCertificate
            );
        }

        this.privateKey = loadedPrivateKey;
        this.certificate = loadedCertificate;
    }

    @NonNull
    @Override
    protected PrivateKey getPrivateKey() {
        return privateKey;
    }

    @NonNull
    @Override
    protected Certificate getCertificate() {
        return certificate;
    }

    @NonNull
    @Override
    protected String getDeviceName() {
        return DEVICE_NAME;
    }

    private static KeyPair generateKeyPair()
            throws Exception {

        KeyPairGenerator generator =
                KeyPairGenerator.getInstance(KEY_ALGORITHM);

        generator.initialize(
                KEY_SIZE_BITS,
                SECURE_RANDOM
        );

        return generator.generateKeyPair();
    }

    private static Certificate createCertificate(
            PublicKey publicKey,
            PrivateKey privateKey) throws Exception {

        long now = System.currentTimeMillis();

        Date notBefore = new Date(now - 60_000L);
        Date notAfter = new Date(now + VALIDITY_MS);

        X500Name subject = new X500Name(CERT_SUBJECT);

        BigInteger serial =
                new BigInteger(160, SECURE_RANDOM);

        if (serial.signum() <= 0) {
            serial = serial.negate().add(BigInteger.ONE);
        }

        JcaX509v3CertificateBuilder builder =
                new JcaX509v3CertificateBuilder(
                        subject,
                        serial,
                        notBefore,
                        notAfter,
                        subject,
                        publicKey
                );

        JcaX509ExtensionUtils extensionUtils =
                new JcaX509ExtensionUtils();

        builder.addExtension(
                Extension.subjectKeyIdentifier,
                false,
                extensionUtils.createSubjectKeyIdentifier(publicKey)
        );

        ContentSigner signer =
                new JcaContentSignerBuilder(CERT_ALGORITHM)
                        .build(privateKey);

        return new JcaX509CertificateConverter()
                .getCertificate(builder.build(signer));
    }

    private static void validateIdentity(
            PrivateKey privateKey,
            Certificate certificate) throws Exception {

        if (!(certificate instanceof java.security.cert.X509Certificate)) {
            throw new SecurityException(
                    "El certificado ADB no es X.509."
            );
        }

        java.security.cert.X509Certificate x509 =
                (java.security.cert.X509Certificate) certificate;

        x509.checkValidity();
        x509.verify(x509.getPublicKey());

        if (!"RSA".equalsIgnoreCase(
                x509.getPublicKey().getAlgorithm())) {
            throw new SecurityException(
                    "El certificado no utiliza RSA."
            );
        }

        if (!"RSA".equalsIgnoreCase(privateKey.getAlgorithm())) {
            throw new SecurityException(
                    "La clave privada no utiliza RSA."
            );
        }

        byte[] challenge = new byte[64];
        SECURE_RANDOM.nextBytes(challenge);

        Signature signer =
                Signature.getInstance(CERT_ALGORITHM);

        signer.initSign(privateKey);
        signer.update(challenge);

        byte[] signedChallenge = signer.sign();

        Signature verifier =
                Signature.getInstance(CERT_ALGORITHM);

        verifier.initVerify(x509.getPublicKey());
        verifier.update(challenge);

        if (!verifier.verify(signedChallenge)) {
            throw new SecurityException(
                    "La clave privada no corresponde " +
                    "al certificado ADB almacenado."
            );
        }
    }

    @Nullable
    private static Certificate readCertificate(
            Context context) throws Exception {

        File file =
                new File(context.getFilesDir(), CERT_FILE);

        if (!file.isFile()) {
            return null;
        }

        try (InputStream input = new FileInputStream(file)) {
            return CertificateFactory
                    .getInstance("X.509")
                    .generateCertificate(input);
        }
    }

    private static void writeCertificate(
            File file,
            Certificate certificate) throws Exception {

        try (FileOutputStream output =
                     new FileOutputStream(file)) {

            output.write(
                    "-----BEGIN CERTIFICATE-----\n"
                            .getBytes(StandardCharsets.US_ASCII)
            );

            output.write(
                    PEM_ENCODER.encode(certificate.getEncoded())
            );

            output.write(
                    "\n-----END CERTIFICATE-----\n"
                            .getBytes(StandardCharsets.US_ASCII)
            );

            output.flush();
            output.getFD().sync();
        }
    }

    @Nullable
    private static PrivateKey readPrivateKey(
            Context context) throws Exception {

        File file =
                new File(context.getFilesDir(), KEY_FILE);

        if (!file.isFile()) {
            return null;
        }

        byte[] encoded;

        try (InputStream input =
                     openEncrypted(context, KEY_FILE)
                             .openFileInput()) {

            encoded = readAll(input);
        }

        try {
            return KeyFactory.getInstance(KEY_ALGORITHM)
                    .generatePrivate(
                            new PKCS8EncodedKeySpec(encoded)
                    );
        } finally {
            java.util.Arrays.fill(encoded, (byte) 0);
        }
    }

    private static void writePrivateKey(
            Context context,
            PrivateKey key) throws Exception {

        byte[] encoded = key.getEncoded();

        if (encoded == null || encoded.length == 0) {
            throw new SecurityException(
                    "No se pudo exportar la clave privada RSA."
            );
        }

        try (OutputStream output =
                     openEncrypted(context, KEY_FILE)
                             .openFileOutput()) {

            output.write(encoded);
            output.flush();

        } finally {
            java.util.Arrays.fill(encoded, (byte) 0);
        }
    }

    // CORREGIDO:
    // La clave cifrada se crea directamente con su nombre definitivo.
    // Nunca se renombra un archivo cifrado con EncryptedFile.

    private static void persistNewIdentity(
            Context context,
            PrivateKey privateKey,
            Certificate certificate) throws Exception {

        File directory = context.getFilesDir();

        File certFinal =
                new File(directory, CERT_FILE);

        File keyFinal =
                new File(directory, KEY_FILE);

        File certTemp =
                new File(directory, CERT_TEMP_FILE);

        if (certFinal.exists() || keyFinal.exists()) {
            throw new IOException(
                    "Ya existe una identidad ADB. " +
                    "Se cancela la generación para protegerla."
            );
        }

        deleteIfExists(certTemp);

        try {

            // El certificado puede escribirse temporalmente
            // porque no está cifrado con EncryptedFile.

            writeCertificate(certTemp, certificate);

            // La clave privada se cifra usando directamente
            // el nombre definitivo KEY_FILE.

            writePrivateKey(context, privateKey);

            // Verificar leyendo con el mismo nombre utilizado
            // durante el cifrado.

            PrivateKey verificationKey =
                    readPrivateKey(context);

            if (verificationKey == null) {
                throw new SecurityException(
                        "No se pudo verificar la clave privada ADB."
                );
            }

            validateIdentity(
                    verificationKey,
                    certificate
            );

            // Solo se renombra el certificado sin cifrar.

            moveNewFile(certTemp, certFinal);

        } catch (Exception e) {

            deleteIfExists(certTemp);

            // Eliminar la clave creada en esta operación
            // si el certificado definitivo aún no se publicó.

            if (!certFinal.exists()) {
                deleteIfExists(keyFinal);
            }

            throw e;
        }
    }

    private static EncryptedFile openEncrypted(
            Context context,
            String fileName) throws Exception {

        MasterKey masterKey =
                new MasterKey.Builder(context)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build();

        return new EncryptedFile.Builder(
                context,
                new File(context.getFilesDir(), fileName),
                masterKey,
                EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB
        ).build();
    }

    private static byte[] readAll(
            InputStream input) throws IOException {

        ByteArrayOutputStream output =
                new ByteArrayOutputStream(4096);

        byte[] buffer = new byte[8192];
        int count;

        while ((count = input.read(buffer)) != -1) {
            if (count > 0) {
                output.write(buffer, 0, count);
            }
        }

        return output.toByteArray();
    }

    private static void moveNewFile(
            File source,
            File destination) throws IOException {

        if (!source.isFile()) {
            throw new IOException(
                    "No existe el archivo temporal: "
                            + source.getName()
            );
        }

        if (destination.exists()) {
            throw new IOException(
                    "Se protege un archivo existente: "
                            + destination.getName()
            );
        }

        if (!source.renameTo(destination)) {
            throw new IOException(
                    "No se pudo publicar el archivo: "
                            + destination.getName()
            );
        }
    }

    private static void deleteIfExists(File file)
            throws IOException {

        if (file.exists() && !file.delete()) {
            throw new IOException(
                    "No se pudo limpiar el archivo temporal: "
                            + file.getName()
            );
        }
    }
}
