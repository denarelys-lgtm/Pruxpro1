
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
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Date;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;

/**
 * PRUX ADB Connection Manager.
 *
 * Gestiona la identidad criptográfica de PRUX para ADB Wireless Debugging.
 *
 * Características:
 * - RSA 2048 bits.
 * - Certificado X.509 autofirmado.
 * - SHA512withRSA.
 * - Subject Key Identifier.
 * - Clave privada cifrada mediante Android Keystore.
 * - AES-256-GCM.
 * - Persistencia de identidad.
 * - Validación de correspondencia entre clave y certificado.
 * - Escritura temporal para reducir el riesgo de archivos incompletos.
 * - No regenera automáticamente una identidad previamente creada.
 */
public final class PruxAdbConnectionManager
        extends AbsAdbConnectionManager {

    // ---------------------------------------------------------
    // CONFIGURACIÓN
    // ---------------------------------------------------------

    private static final String CERT_FILE =
            "prux_adb_cert.pem";

    private static final String KEY_FILE =
            "prux_adb_private.key";

    private static final String CERT_TEMP_FILE =
            "prux_adb_cert.pem.tmp";

    private static final String KEY_TEMP_FILE =
            "prux_adb_private.key.tmp";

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

    // ---------------------------------------------------------
    // SINGLETON
    // ---------------------------------------------------------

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

        // -----------------------------------------------------
        // CASO 1: IDENTIDAD EXISTENTE
        // -----------------------------------------------------

        if (certExists && keyExists) {

            loadedPrivateKey =
                    readPrivateKey(context);

            loadedCertificate =
                    readCertificate(context);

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
        }

        // -----------------------------------------------------
        // CASO 2: IDENTIDAD INCOMPLETA
        // -----------------------------------------------------

        else if (certExists || keyExists) {

            throw new IOException(
                    "La identidad ADB de PRUX está incompleta. " +
                    "Falta el certificado o la clave privada. " +
                    "No se generará una identidad nueva automáticamente."
            );
        }

        // -----------------------------------------------------
        // CASO 3: PRIMERA INSTALACIÓN
        // -----------------------------------------------------

        else {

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

    // ---------------------------------------------------------
    // CONTRATO ADB
    // ---------------------------------------------------------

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

    // ---------------------------------------------------------
    // GENERACIÓN RSA
    // ---------------------------------------------------------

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

    // ---------------------------------------------------------
    // GENERACIÓN DEL CERTIFICADO X.509
    // ---------------------------------------------------------

    private static Certificate createCertificate(
            PublicKey publicKey,
            PrivateKey privateKey) throws Exception {

        long now = System.currentTimeMillis();

        Date notBefore =
                new Date(now - 60_000L);

        Date notAfter =
                new Date(now + VALIDITY_MS);

        X500Name subject =
                new X500Name(CERT_SUBJECT);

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

        // Subject Key Identifier

        JcaX509ExtensionUtils extensionUtils =
                new JcaX509ExtensionUtils();

        builder.addExtension(
                Extension.subjectKeyIdentifier,
                false,
                extensionUtils.createSubjectKeyIdentifier(
                        publicKey
                )
        );

        ContentSigner signer =
                new JcaContentSignerBuilder(CERT_ALGORITHM)
                        .build(privateKey);

        return new JcaX509CertificateConverter()
                .getCertificate(
                        builder.build(signer)
                );
    }

    // ---------------------------------------------------------
    // VALIDACIÓN DE IDENTIDAD
    // ---------------------------------------------------------

    private static void validateIdentity(
            PrivateKey privateKey,
            Certificate certificate) throws Exception {

        if (!(certificate instanceof X509Certificate)) {

            throw new SecurityException(
                    "El certificado ADB no es X.509."
            );
        }

        X509Certificate x509 =
                (X509Certificate) certificate;

        // Comprobar vigencia.

        x509.checkValidity();

        // Comprobar que el certificado es autofirmado
        // y que su firma es válida.

        x509.verify(x509.getPublicKey());

        // Comprobar algoritmo RSA.

        if (!"RSA".equalsIgnoreCase(
                x509.getPublicKey().getAlgorithm())) {

            throw new SecurityException(
                    "El certificado no utiliza RSA."
            );
        }

        if (!"RSA".equalsIgnoreCase(
                privateKey.getAlgorithm())) {

            throw new SecurityException(
                    "La clave privada no utiliza RSA."
            );
        }

        // Comprobar que la clave privada corresponde
        // exactamente al certificado almacenado.

        byte[] challenge = new byte[64];

        SECURE_RANDOM.nextBytes(challenge);

        Signature signer =
                Signature.getInstance(CERT_ALGORITHM);

        signer.initSign(privateKey);

        signer.update(challenge);

        byte[] signedChallenge =
                signer.sign();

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

    // ---------------------------------------------------------
    // LECTURA DEL CERTIFICADO
    // ---------------------------------------------------------

    @Nullable
    private static Certificate readCertificate(
            Context context) throws Exception {

        File file =
                new File(context.getFilesDir(), CERT_FILE);

        if (!file.isFile()) {
            return null;
        }

        try (InputStream input =
                     new FileInputStream(file)) {

            return CertificateFactory
                    .getInstance("X.509")
                    .generateCertificate(input);
        }
    }

    // ---------------------------------------------------------
    // GUARDADO DEL CERTIFICADO
    // ---------------------------------------------------------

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
                    PEM_ENCODER.encode(
                            certificate.getEncoded()
                    )
            );

            output.write(
                    "\n-----END CERTIFICATE-----\n"
                            .getBytes(StandardCharsets.US_ASCII)
            );

            output.flush();

            output.getFD().sync();
        }
    }

    // ---------------------------------------------------------
    // LECTURA DE CLAVE PRIVADA
    // ---------------------------------------------------------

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

            // Elimina la copia temporal de los bytes
            // de la clave privada de la memoria.

            java.util.Arrays.fill(encoded, (byte) 0);
        }
    }

    // ---------------------------------------------------------
    // ESCRITURA DE CLAVE PRIVADA CIFRADA
    // ---------------------------------------------------------

    private static void writePrivateKey(
            Context context,
            String fileName,
            PrivateKey key) throws Exception {

        byte[] encoded = key.getEncoded();

        if (encoded == null || encoded.length == 0) {

            throw new SecurityException(
                    "No se pudo exportar la clave privada RSA."
            );
        }

        try (OutputStream output =
                     openEncrypted(context, fileName)
                             .openFileOutput()) {

            output.write(encoded);

            output.flush();
        } finally {

            java.util.Arrays.fill(encoded, (byte) 0);
        }
    }

    // ---------------------------------------------------------
    // PERSISTENCIA INICIAL
    // ---------------------------------------------------------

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

        File keyTemp =
                new File(directory, KEY_TEMP_FILE);

        // No sobrescribir jamás una identidad existente.

        if (certFinal.exists() || keyFinal.exists()) {

            throw new IOException(
                    "Ya existe una identidad ADB. " +
                    "Se cancela la generación para protegerla."
            );
        }

        deleteIfExists(certTemp);
        deleteIfExists(keyTemp);

        try {

            // Primero escribir los archivos temporales.

            writeCertificate(certTemp, certificate);

            writePrivateKey(
                    context,
                    KEY_TEMP_FILE,
                    privateKey
            );

            // Verificar que la clave temporal se pueda recuperar.

            PrivateKey verificationKey =
                    readPrivateKeyFromFile(context, KEY_TEMP_FILE);

            validateIdentity(
                    verificationKey,
                    certificate
            );

            // Publicar los archivos definitivos.
            // Ambos se encuentran en el mismo directorio.

            moveNewFile(certTemp, certFinal);

            moveNewFile(keyTemp, keyFinal);

        } catch (Exception e) {

            // No dejar temporales que puedan confundirse
            // con una identidad válida.

            deleteIfExists(certTemp);
            deleteIfExists(keyTemp);

            // Si la publicación quedó incompleta,
            // eliminar solamente los archivos creados
            // durante esta operación inicial.

            if (!certFinal.exists() || !keyFinal.exists()) {
                deleteIfExists(certFinal);
                deleteIfExists(keyFinal);
            }

            throw e;
        }
    }

    // ---------------------------------------------------------
    // RECUPERACIÓN DE CLAVE TEMPORAL
    // ---------------------------------------------------------

    private static PrivateKey readPrivateKeyFromFile(
            Context context,
            String fileName) throws Exception {

        byte[] encoded;

        try (InputStream input =
                     openEncrypted(context, fileName)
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

    // ---------------------------------------------------------
    // ANDROID KEYSTORE + AES-256-GCM
    // ---------------------------------------------------------

    private static EncryptedFile openEncrypted(
            Context context,
            String fileName) throws Exception {

        MasterKey masterKey =
                new MasterKey.Builder(context)
                        .setKeyScheme(
                                MasterKey.KeyScheme.AES256_GCM
                        )
                        .build();

        return new EncryptedFile.Builder(
                context,
                new File(context.getFilesDir(), fileName),
                masterKey,
                EncryptedFile.FileEncryptionScheme
                        .AES256_GCM_HKDF_4KB
        ).build();
    }

    // ---------------------------------------------------------
    // UTILIDADES
    // ---------------------------------------------------------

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
