package com.sidis.maintenanceservice.infrastructure.mtls;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

/**
 * CA descartável para os testes de mTLS: replica em Java o que o pki/generate-certs.sh faz
 * (CA própria, certificado com SANs localhost/127.0.0.1 e EKU serverAuth + clientAuth).
 * Cada instância é uma CA diferente, o que permite simular um cliente "de outra CA".
 */
final class TestPki {

    static final String PASSWORD = "test-pki-password";

    private final KeyPair caKeys;
    private final X509Certificate caCert;
    private final KeyPair leafKeys;
    private final X509Certificate leafCert;

    TestPki(String caName) throws Exception {
        this.caKeys = newKeyPair();
        this.caCert = sign(new X500Name("CN=" + caName), caKeys, new X500Name("CN=" + caName), caKeys, true);
        this.leafKeys = newKeyPair();
        this.leafCert = sign(new X500Name("CN=localhost, O=SIDIS G6 3DA tests"), leafKeys,
                new X500Name("CN=" + caName), caKeys, false);
    }

    /** Keystore PKCS12 com a chave e a cadeia (certificado + CA), como o keystore.p12 de cada serviço. */
    KeyStore keyStore() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("identity", leafKeys.getPrivate(), PASSWORD.toCharArray(), new Certificate[]{leafCert, caCert});
        return ks;
    }

    /** Truststore PKCS12 só com o certificado da CA, como o truststore.p12. */
    KeyStore trustStore() throws Exception {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        ts.setCertificateEntry("ca", caCert);
        return ts;
    }

    Path writeKeyStore(Path dir) throws Exception {
        return write(keyStore(), dir.resolve("keystore.p12"));
    }

    Path writeTrustStore(Path dir) throws Exception {
        return write(trustStore(), dir.resolve("truststore.p12"));
    }

    KeyManagerFactory keyManagers() throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore(), PASSWORD.toCharArray());
        return kmf;
    }

    TrustManagerFactory trustManagers() throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore());
        return tmf;
    }

    /** SSLContext de cliente que confia nesta CA; com {@code presentCertificate} apresenta também o certificado. */
    SSLContext clientContext(boolean presentCertificate) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(presentCertificate ? keyManagers().getKeyManagers() : null, trustManagers().getTrustManagers(), null);
        return ctx;
    }

    /** SSLContext que apresenta o certificado {@code identity} e confia na CA {@code trusted}. */
    static SSLContext clientContext(TestPki identity, TestPki trusted) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(identity.keyManagers().getKeyManagers(), trusted.trustManagers().getTrustManagers(), null);
        return ctx;
    }

    private static Path write(KeyStore store, Path file) throws Exception {
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file)) {
            store.store(out, PASSWORD.toCharArray());
        }
        return file;
    }

    private static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static X509Certificate sign(X500Name subject, KeyPair subjectKeys, X500Name issuer, KeyPair issuerKeys,
                                        boolean ca) throws Exception {
        Instant now = Instant.now();
        X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                issuer,
                BigInteger.valueOf(now.toEpochMilli()).add(BigInteger.valueOf(System.nanoTime() & 0xffff)),
                Date.from(now.minus(Duration.ofMinutes(5))),
                Date.from(now.plus(Duration.ofDays(1))),
                subject,
                subjectKeys.getPublic());
        if (ca) {
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
            builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
        } else {
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            builder.addExtension(Extension.keyUsage, true,
                    new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
            builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(
                    new KeyPurposeId[]{KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth}));
            builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[]{
                    new GeneralName(GeneralName.dNSName, "localhost"),
                    new GeneralName(GeneralName.iPAddress, "127.0.0.1")}));
        }
        return new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(issuerKeys.getPrivate())));
    }
}
