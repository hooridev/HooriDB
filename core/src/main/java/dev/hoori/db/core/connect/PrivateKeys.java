package dev.hoori.db.core.connect;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Parses client private keys from PEM (unencrypted or encrypted PKCS#8, PKCS#1 RSA, SEC1 EC,
 * including legacy OpenSSL {@code DEK-Info} encryption) or raw DER PKCS#8 without external crypto
 * libraries.
 */
final class PrivateKeys {

  private static final List<String> ALGORITHMS = List.of("RSA", "EC", "Ed25519", "Ed448");
  private static final String PEM_PREFIX = "-----" + "BEGIN ";
  private static final String PEM_END = "-----" + "END ";
  private static final String PEM_SUFFIX = "-----";
  private static final String LABEL_PKCS8 = "PRIVATE" + " KEY";
  private static final String LABEL_PKCS8_ENC = "ENCRYPTED " + LABEL_PKCS8;
  private static final String LABEL_RSA = "RSA " + LABEL_PKCS8;
  private static final String LABEL_EC = "EC " + LABEL_PKCS8;
  private static final String AES_CBC = "AES/CBC/PKCS5Padding";

  // ASN.1 DER: SEQUENCE { OID 1.2.840.113549.1.1.1 (rsaEncryption), NULL }
  private static final byte[] RSA_ALG_ID = {
    0x30,
    0x0d,
    0x06,
    0x09,
    0x2a,
    (byte) 0x86,
    0x48,
    (byte) 0x86,
    (byte) 0xf7,
    0x0d,
    0x01,
    0x01,
    0x01,
    0x05,
    0x00
  };
  // ASN.1 DER: OID 1.2.840.10045.2.1 (id-ecPublicKey)
  private static final byte[] EC_OID = {0x06, 0x07, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 2, 1
  };
  private static final byte[] VERSION_ZERO = {0x02, 0x01, 0x00};

  private PrivateKeys() {}

  record PemBlock(String label, Map<String, String> headers, byte[] der) {}

  /** Reads a private key from raw file bytes (PEM or DER PKCS#8). */
  static PrivateKey parse(byte[] bytes, char[] passphrase) throws GeneralSecurityException {
    var block = findKeyBlock(bytes);
    if (block == null) {
      return decodePkcs8(bytes);
    }
    return switch (block.label()) {
      case LABEL_PKCS8 -> decodePkcs8(block.der());
      case LABEL_PKCS8_ENC -> decodeEncryptedPkcs8(block.der(), passphrase);
      case LABEL_RSA -> decodeRsa(decryptLegacyIfNeeded(block, passphrase));
      case LABEL_EC -> decodeEc(decryptLegacyIfNeeded(block, passphrase));
      default ->
        throw new GeneralSecurityException("Unsupported private key format: " + block.label());
    };
  }

  /** Whether the raw bytes contain a recognized PEM private key block. */
  static boolean hasPemKey(byte[] bytes) {
    return findKeyBlock(bytes) != null;
  }

  private static PemBlock findKeyBlock(byte[] bytes) {
    var text = new String(bytes, StandardCharsets.ISO_8859_1);
    int pos = 0;
    while (pos < text.length()) {
      int start = text.indexOf(PEM_PREFIX, pos);
      if (start < 0) {
        return null;
      }
      int labelStart = start + PEM_PREFIX.length();
      int labelEnd = text.indexOf(PEM_SUFFIX, labelStart);
      if (labelEnd < 0) {
        return null;
      }
      var label = text.substring(labelStart, labelEnd).strip();
      var endMarker = PEM_END + label + PEM_SUFFIX;
      int end = text.indexOf(endMarker, labelEnd + PEM_SUFFIX.length());
      if (end < 0) {
        return null;
      }
      if (isKeyLabel(label)) {
        return parsePemBody(label, text.substring(labelEnd + PEM_SUFFIX.length(), end));
      }
      pos = end + endMarker.length();
    }
    return null;
  }

  private static boolean isKeyLabel(String label) {
    return label.equals(LABEL_PKCS8)
        || label.equals(LABEL_PKCS8_ENC)
        || label.equals(LABEL_RSA)
        || label.equals(LABEL_EC);
  }

  private static PemBlock parsePemBody(String label, String body) {
    var headers = new LinkedHashMap<String, String>();
    var base64 = new StringBuilder();
    for (var raw : body.split("\\R")) {
      var line = raw.strip();
      int colon = line.indexOf(':');
      if (colon > 0 && base64.isEmpty()) {
        headers.put(
            line.substring(0, colon).strip().toLowerCase(Locale.ROOT),
            line.substring(colon + 1).strip());
      } else if (!line.isEmpty()) {
        base64.append(line);
      }
    }
    return new PemBlock(label, headers, Base64.getDecoder().decode(base64.toString()));
  }

  private static PrivateKey decodePkcs8(byte[] der) throws GeneralSecurityException {
    var spec = new PKCS8EncodedKeySpec(der);
    GeneralSecurityException last = null;
    for (var algorithm : ALGORITHMS) {
      try {
        return KeyFactory.getInstance(algorithm).generatePrivate(spec);
      } catch (GeneralSecurityException e) {
        last = e;
      }
    }
    throw new GeneralSecurityException("Unsupported or invalid PKCS#8 private key.", last);
  }

  private static PrivateKey decodeEncryptedPkcs8(byte[] der, char[] passphrase)
      throws GeneralSecurityException {
    EncryptedPrivateKeyInfo epki;
    try {
      epki = new EncryptedPrivateKeyInfo(der);
    } catch (IOException e) {
      throw new GeneralSecurityException("Invalid encrypted PKCS#8 private key.", e);
    }
    var pbeSpec = new PBEKeySpec(passphrase);
    try {
      var alg = epki.getAlgName();
      var secret = SecretKeyFactory.getInstance(alg).generateSecret(pbeSpec);
      var cipher = Cipher.getInstance(alg);
      cipher.init(Cipher.DECRYPT_MODE, secret, epki.getAlgParameters());
      var decrypted = epki.getKeySpec(cipher);
      return decodePkcs8(decrypted.getEncoded());
    } catch (GeneralSecurityException e) {
      throw passphraseFailure(passphrase, e);
    } finally {
      pbeSpec.clearPassword();
    }
  }

  private static byte[] decryptLegacyIfNeeded(PemBlock block, char[] passphrase)
      throws GeneralSecurityException {
    var dekInfo = block.headers().get("dek-info");
    if (dekInfo == null) {
      return block.der();
    }
    int comma = dekInfo.indexOf(',');
    if (comma <= 0) {
      throw new GeneralSecurityException("Invalid PEM DEK-Info header.");
    }
    var cipherName = dekInfo.substring(0, comma).strip().toUpperCase(Locale.ROOT);
    byte[] iv = HexFormat.of().parseHex(dekInfo.substring(comma + 1).strip());
    var spec = legacyCipher(cipherName);
    byte[] keyBytes = evpBytesToKey(passphrase, iv, spec.keyLength());
    try {
      var cipher = Cipher.getInstance(spec.transformation());
      cipher.init(
          Cipher.DECRYPT_MODE,
          new SecretKeySpec(keyBytes, spec.algorithm()),
          new IvParameterSpec(iv));
      return cipher.doFinal(block.der());
    } catch (GeneralSecurityException e) {
      throw passphraseFailure(passphrase, e);
    } finally {
      Arrays.fill(keyBytes, (byte) 0);
    }
  }

  private record LegacyCipher(String algorithm, String transformation, int keyLength) {}

  private static LegacyCipher legacyCipher(String name) throws GeneralSecurityException {
    return switch (name) {
      case "AES-128-CBC" -> new LegacyCipher("AES", AES_CBC, 16);
      case "AES-192-CBC" -> new LegacyCipher("AES", AES_CBC, 24);
      case "AES-256-CBC" -> new LegacyCipher("AES", AES_CBC, 32);
      case "DES-EDE3-CBC" -> new LegacyCipher("DESede", "DESede/CBC/PKCS5Padding", 24);
      default -> throw new GeneralSecurityException("Unsupported PEM key cipher: " + name);
    };
  }

  // OpenSSL EVP_BytesToKey with MD5 and the first 8 bytes of IV as salt.
  private static byte[] evpBytesToKey(char[] passphrase, byte[] iv, int keyLength)
      throws GeneralSecurityException {
    var salt = Arrays.copyOf(iv, Math.min(8, iv.length));
    byte[] pwBytes = utf8Bytes(passphrase);
    var md5 = MessageDigest.getInstance("MD5"); // Required only to import existing legacy PEM keys.
    byte[] derived = new byte[keyLength];
    byte[] previous = new byte[0];
    int offset = 0;
    try {
      while (offset < keyLength) {
        md5.reset();
        if (previous.length > 0) {
          md5.update(previous);
        }
        md5.update(pwBytes);
        md5.update(salt);
        previous = md5.digest();
        int take = Math.min(previous.length, keyLength - offset);
        System.arraycopy(previous, 0, derived, offset, take);
        offset += take;
      }
      return derived;
    } finally {
      Arrays.fill(pwBytes, (byte) 0);
      Arrays.fill(previous, (byte) 0);
    }
  }

  static byte[] utf8Bytes(char[] chars) {
    ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars));
    byte[] out = new byte[encoded.remaining()];
    encoded.get(out);
    if (encoded.hasArray()) {
      Arrays.fill(encoded.array(), (byte) 0);
    }
    return out;
  }

  private static PrivateKey decodeRsa(byte[] pkcs1) throws GeneralSecurityException {
    byte[] pkcs8 = derSequence(VERSION_ZERO, RSA_ALG_ID, derTag(0x04, pkcs1));
    return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
  }

  private static PrivateKey decodeEc(byte[] sec1) throws GeneralSecurityException {
    byte[] curveOid = extractSec1CurveOid(sec1);
    byte[] algId = derSequence(EC_OID, curveOid);
    byte[] pkcs8 = derSequence(VERSION_ZERO, algId, derTag(0x04, sec1));
    return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
  }

  // SEC1 ECPrivateKey: SEQUENCE { version INTEGER(1), privateKey OCTET STRING, [0] EXPLICIT OID }
  private static byte[] extractSec1CurveOid(byte[] sec1) throws GeneralSecurityException {
    var outer = readTlv(sec1, 0);
    if (outer.tag() != 0x30) {
      throw new GeneralSecurityException("Invalid EC private key structure.");
    }
    int pos = outer.valueStart();
    int end = outer.valueEnd();
    while (pos < end) {
      var element = readTlv(sec1, pos);
      if (element.tag() == 0xa0) {
        return Arrays.copyOfRange(sec1, element.valueStart(), element.valueEnd());
      }
      pos = element.valueEnd();
    }
    throw new GeneralSecurityException("EC private key does not name its curve OID.");
  }

  private record Tlv(int tag, int valueStart, int valueEnd) {}

  private static Tlv readTlv(byte[] data, int offset) throws GeneralSecurityException {
    if (offset + 2 > data.length) {
      throw new GeneralSecurityException("Truncated ASN.1 structure.");
    }
    int tag = data[offset] & 0xff;
    int first = data[offset + 1] & 0xff;
    int pos = offset + 2;
    int length;
    if ((first & 0x80) == 0) {
      length = first;
    } else {
      int count = first & 0x7f;
      if (count == 0 || count > 4 || pos + count > data.length) {
        throw new GeneralSecurityException("Unsupported ASN.1 length.");
      }
      length = 0;
      for (int i = 0; i < count; i++) {
        length = (length << 8) | (data[pos++] & 0xff);
      }
    }
    if (length < 0 || length > data.length - pos) {
      throw new GeneralSecurityException("ASN.1 element exceeds input.");
    }
    return new Tlv(tag, pos, pos + length);
  }

  private static byte[] derSequence(byte[]... parts) {
    var body = new ByteArrayOutputStream();
    for (var part : parts) {
      body.writeBytes(part);
    }
    return derTag(0x30, body.toByteArray());
  }

  private static byte[] derTag(int tag, byte[] content) {
    var out = new ByteArrayOutputStream(content.length + 5);
    out.write(tag);
    int len = content.length;
    if (len < 128) {
      out.write(len);
    } else {
      int bytes = (32 - Integer.numberOfLeadingZeros(len) + 7) / 8;
      out.write(0x80 | bytes);
      for (int shift = (bytes - 1) * 8; shift >= 0; shift -= 8) {
        out.write((len >> shift) & 0xff);
      }
    }
    out.writeBytes(content);
    return out.toByteArray();
  }

  private static GeneralSecurityException passphraseFailure(
      char[] passphrase, GeneralSecurityException cause) {
    var message = passphrase.length == 0
        ? "The private key is encrypted and requires a passphrase."
        : "Could not decrypt the private key. Check the passphrase.";
    return new GeneralSecurityException(message, cause);
  }
}
