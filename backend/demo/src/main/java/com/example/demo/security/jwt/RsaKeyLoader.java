package com.example.demo.security.jwt;

import com.example.demo.config.JwtProperties;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Objects;
import org.springframework.core.io.Resource;
import org.springframework.security.converter.RsaKeyConverters;

/**
 * Charge et valide une paire de clés RSA (PKCS#8 privée / X.509 publique) depuis des ressources
 * externes ou des variables d'environnement PEM. Ne génère jamais de clé silencieusement.
 */
public final class RsaKeyLoader {

    public static final int MINIMUM_RSA_KEY_BITS = 2048;

    private static final byte[] KEY_PAIR_PROBE = "smartcampus-rs256-keypair-probe".getBytes(StandardCharsets.UTF_8);

    public record RsaKeyMaterial(RSAPublicKey publicKey, RSAPrivateKey privateKey) {
        public RsaKeyMaterial {
            Objects.requireNonNull(publicKey, "publicKey is required");
            Objects.requireNonNull(privateKey, "privateKey is required");
        }

        @Override
        public String toString() {
            return "RsaKeyMaterial[bits=" + publicKey.getModulus().bitLength() + ", privateKey=<redacted>]";
        }
    }

    private RsaKeyLoader() {
    }

    public static RsaKeyMaterial loadAndValidate(JwtProperties properties) {
        Objects.requireNonNull(properties, "properties is required");
        properties.validateForActiveUse();

        RSAPublicKey publicKey = loadPublicKey(properties.publicKeyLocation(), properties.publicKeyPem());
        RSAPrivateKey privateKey = loadPrivateKey(properties.privateKeyLocation(), properties.privateKeyPem());

        validateKeyStrength(publicKey, privateKey);
        validateKeyPairMatch(publicKey, privateKey);
        return new RsaKeyMaterial(publicKey, privateKey);
    }

    public static RSAPublicKey loadPublicKey(Resource location, String pem) {
        try (InputStream in = openKeyStream(location, pem, "public")) {
            RSAPublicKey key = RsaKeyConverters.x509().convert(in);
            if (key == null) {
                throw new IllegalStateException("Unable to parse RSA public key (X.509 PEM expected).");
            }
            return key;
        } catch (IllegalStateException exception) {
            throw exception;
        } catch (RuntimeException | IOException exception) {
            throw new IllegalStateException("Failed to load RSA public key from configured source.", exception);
        }
    }

    public static RSAPrivateKey loadPrivateKey(Resource location, String pem) {
        try (InputStream in = openKeyStream(location, pem, "private")) {
            RSAPrivateKey key = RsaKeyConverters.pkcs8().convert(in);
            if (key == null) {
                throw new IllegalStateException("Unable to parse RSA private key (PKCS#8 PEM expected).");
            }
            return key;
        } catch (IllegalStateException exception) {
            throw exception;
        } catch (RuntimeException | IOException exception) {
            throw new IllegalStateException("Failed to load RSA private key from configured source.", exception);
        }
    }

    private static InputStream openKeyStream(Resource location, String pem, String keyKind) throws IOException {
        if (location != null) {
            if (!location.exists() || !location.isReadable()) {
                throw new IllegalStateException("Configured RSA " + keyKind + " key resource is missing or unreadable.");
            }
            return location.getInputStream();
        }
        if (pem != null && !pem.isBlank()) {
            String normalizedPem = pem.replace("\\n", "\n").trim();
            return new ByteArrayInputStream(normalizedPem.getBytes(StandardCharsets.UTF_8));
        }
        throw new IllegalStateException("No RSA " + keyKind + " key source configured.");
    }

    private static void validateKeyStrength(RSAPublicKey publicKey, RSAPrivateKey privateKey) {
        int publicBits = publicKey.getModulus().bitLength();
        int privateBits = privateKey.getModulus().bitLength();
        if (publicBits < MINIMUM_RSA_KEY_BITS || privateBits < MINIMUM_RSA_KEY_BITS) {
            throw new IllegalStateException(
                    "RSA key size must be at least " + MINIMUM_RSA_KEY_BITS + " bits for RS256.");
        }
    }

    private static void validateKeyPairMatch(RSAPublicKey publicKey, RSAPrivateKey privateKey) {
        if (!publicKey.getModulus().equals(privateKey.getModulus())) {
            throw new IllegalStateException("Configured RSA public and private keys do not belong to the same key pair.");
        }
        try {
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(privateKey);
            signer.update(KEY_PAIR_PROBE);
            byte[] signature = signer.sign();

            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey);
            verifier.update(KEY_PAIR_PROBE);
            if (!verifier.verify(signature)) {
                throw new IllegalStateException("Configured RSA key pair failed RS256 sign/verify consistency check.");
            }
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Configured RSA key pair failed RS256 consistency verification.", exception);
        }
    }
}
