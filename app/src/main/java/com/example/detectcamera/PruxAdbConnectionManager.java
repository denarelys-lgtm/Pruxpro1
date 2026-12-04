package com.example.detectcamera; // Ajustar el package name según tu proyecto

import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;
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
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Date;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbKeyPair;

/**
 * PruxAdbConnectionManager: Genera identidad RSA + X.509 para ADB sin Root.
 */
public final class PruxAdbConnectionManager extends AbsAdbConnectionManager {

    private static final String CERT_FILE = "prux_adb_cert.pem";
    private static final String KEY_FILE  = "prux_adb_private.key";

    private static final String CERT_ALGORITHM = "SHA384withRSA";
    private static final int    KEY_SIZE_BITS  = 2048;

    private static final Base64.Encoder PEM_ENCODER =
            Base64.getMimeEncoder(76, new byte[]{'\n'});
    private static final Base64.Decoder PEM_DECODER = Base64.getMimeDecoder();

    private static volatile PruxAdbConnectionManager instance;

    private final PrivateKey privateKey;
    private final Certificate certificate;

    public static PruxAdbConnectionManager getInstance(@NonNull Context context) throws Exception {
        if (instance == null) {
            synchronized (PruxAdbConnectionManager.class) {
                if (instance == null) {
                    instance = new PruxAdbConnectionManager(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private PruxAdbConnectionManager(Context context) throws Exception {
        setApi(Build.VERSION.SDK_INT);

        PrivateKey pk = readPrivateKey(context);
        Certificate ct = readCertificate(context);

        if (pk == null || ct == null) {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(KEY_SIZE_BITS, new SecureRandom());
            KeyPair pair = kpg.generateKeyPair();

            long now = System.currentTimeMillis();
            Date notBefore = new Date(now - 60_000L);
            Date notAfter  = new Date(now + (3650L * 24L * 60L * 60L * 1000L));

            X500Name subject = new X500Name("CN=Prux-ADB, O=DevTeam");
            BigInteger serial = BigInteger.valueOf(System.nanoTime()).abs();

            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    subject, serial, notBefore, notAfter, subject, pair.getPublic());

            JcaX509ExtensionUtils extUtils = new JcaX509ExtensionUtils();
            builder.addExtension(Extension.subjectKeyIdentifier, false,
                    extUtils.createSubjectKeyIdentifier(pair.getPublic()));

            ContentSigner signer = new JcaContentSignerBuilder(CERT_ALGORITHM)
                    .build(pair.getPrivate());

            ct = new JcaX509CertificateConverter().getCertificate(builder.build(signer));
            pk = pair.getPrivate();

            writePrivateKey(context, pk);
            writeCertificate(context, ct);
        }

        this.privateKey  = pk;
        this.certificate = ct;
    }

    // ---- API que exige la librería AbsAdbConnectionManager ----

    @NonNull
    @Override
    protected AdbKeyPair getAdbKeyPair() {
        return new AdbKeyPair(privateKey, certificate);
    }

    @NonNull
    @Override
    protected String getDeviceName() {
        return "Prux-ADB-Host";
    }

    // ---- Persistencia ----

    private static File certFile(Context ctx) { return new File(ctx.getFilesDir(), CERT_FILE); }
    private static File keyFile(Context ctx)  { return new File(ctx.getFilesDir(), KEY_FILE); }

    private static EncryptedFile encryptedKeyFile(Context ctx) throws Exception {
        MasterKey masterKey = new MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build();
        return new EncryptedFile.Builder(
                ctx,
                keyFile(ctx),
                masterKey,
                EncryptedFile.FileEncryptionScheme.AES256_SIV)
                .build();
    }

    private static PrivateKey readPrivateKey(Context ctx) {
        try {
            if (!keyFile(ctx).exists()) return null;
            EncryptedFile ef = encryptedKeyFile(ctx);
            String pem = readAll(ef.openFileInput());
            byte[] der = PEM_DECODER.decode(stripPem(pem));
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
            return KeyFactory.getInstance("RSA").generatePrivate(spec);
        } catch (Exception e) {
            return null;
        }
    }

    private static Certificate readCertificate(Context ctx) {
        try {
            if (!certFile(ctx).exists()) return null;
            try (InputStream in = new FileInputStream(certFile(ctx))) {
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                return cf.generateCertificate(in);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static void writePrivateKey(Context ctx, PrivateKey key) throws Exception {
        byte[] der = key.getEncoded();
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + PEM_ENCODER.encodeToString(der)
                + "\n-----END PRIVATE KEY-----\n";
        EncryptedFile ef = encryptedKeyFile(ctx);
        try (FileOutputStream out = ef.openFileOutput()) {
            out.write(pem.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void writeCertificate(Context ctx, Certificate cert) throws Exception {
        try (FileOutputStream out = new FileOutputStream(certFile(ctx))) {
            out.write(cert.getEncoded());
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String stripPem(String pem) {
        return pem.replaceAll("-----BEGIN [^-]+-----", "")
                .replaceAll("-----END [^-]+-----", "")
                .replaceAll("\\s", "");
    }
}
