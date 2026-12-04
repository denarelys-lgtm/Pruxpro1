package com.example.detectcamera; // Ajustar el package name según tu proyecto

import android.content.Context;
import android.os.Build;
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
import java.security.*;

/**
 * PruxAdbConnectionManager: Genera identidad RSA + X.509 para ADB sin Root.
 * 
 * Uso recomendado:
 * 1. Ejecutar una vez en el dispositivo objetivo: adb pair --hostkey=<public-key-pem> <device-id>
 *    (Donde <public-key-pem> se obtiene leyendo "prux_adb_cert.pem").
 * 2. Luego conecta automáticamente con getDeviceName()="Prux".
 */
public final class PruxAdbConnectionManager extends AbsAdbConnectionManager {

    private static final String CERT_FILE = "prux_adb_cert.pem"; // Archivo público en /data/data/.../files
    private static final String KEY_FILE  = "prux_adb_private.key"; // Clave privada encriptada

    // SHA384withRSA es moderno y compatible con Android 16, SHA512 también funciona bien.
    private static final String CERT_ALGORITHM = "SHA384withRSA"; 
    private static final int    KEY_SIZE_BITS  = 2048; 

    /** MIME-style Base64 encoder wrapping at 76 chars per line (PEM standard). */
    private static final Base64.Encoder PEM_ENCODER =
            Base64.getMimeEncoder(76, new byte[]{'\n'});

    private static volatile PruxAdbConnectionManager instance;

    private final PrivateKey privateKey;
    private final Certificate certificate;

    public static PruxAdbConnectionManager getInstance(@NonNull Context context) throws Exception {
        if (instance == null) {
            synchronized (PruxAdbConnectionManager.class) {
                if (instance == null) {
                    // Usamos ApplicationContext para evitar fugas de contexto si el app se reinicia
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
            // Generar identidad única por primera vez o si faltan archivos persistentes
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            SecureRandom sr = new SecureRandom(); 
            kpg.initialize(KEY_SIZE_BITS, sr);
            
            KeyPair pair = kpg.generateKeyPair();

            // Usamos una firma autofirmada con el mismo CN para máxima compatibilidad "Out-of-the-box"
            long now = System.currentTimeMillis();
            Date notBefore = new Date(now - 60_000L);      
            Date notAfter  = new Date(now + (3650L * 24L * 60L * 60L * 1000L)); 

            X500Name subject = new X500Name("CN=Prux-ADB, O=DevTeam"); 
            BigInteger serial = BigInteger.valueOf(System.nanoTime()).abs();

            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    subject, serial, notBefore, notAfter, subject, pair.getPublic());

            // Subject Key Identifier: Ayuda a ADB a vincular la cert con la pub-key rápidamente.
            JcaX509ExtensionUtils extUtils = new JcaX509ExtensionUtils();
            builder.addExtension(Extension.subjectKeyIdentifier, false,
                    extUtils.createSubjectKeyIdentifier(pair.getPublic()));

            ContentSigner signer = new JcaContentSignerBuilder(CERT_ALGORITHM).build(pk);

            ct = (JcaX509CertificateConverter)new JcaX509v3CertificateBuilder().getCertificate(builder.build(signer));
            
            // Persistir archivos para evitar regeneración al reiniciar el app (siempre que no cambie la seed)
            writePrivateKey(context, pk); 
        } else {
             this.privateKey  = pk;
             this.certificate = ct;
        }

        this.privateKey  = pk;
        this.certificate = ct;
    }

    @NonNull @Override protected PrivateKey getPrivateKey() { return privateKey; }

    @NonNull @Override protected Certificate getCertificate() { return certificate; }

    @NonNull 
    private String generateHostString(String deviceName) {
         // ADB espera un nombre de host que coincida con lo que devuelve getDeviceName().
         // Para "adb pair --hostkey=...", el cliente busca una clave pública asociada a ese nombre.
         return "Prux"; 
    }

    @NonNull @Override
    protected String      getDeviceName()  { 
        // Retornar exactamente lo que se use en 'adb pair' o la identidad visual del dispositivo.
        // Esto ayuda al usuario a identificar qué está conectando si hay varios dispositivos.
        return "Prux-ADB-Host"; 
    }
}
