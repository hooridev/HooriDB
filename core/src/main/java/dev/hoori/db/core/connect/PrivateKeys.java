package dev.hoori.db.core.connect;

import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.KeyPair;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Parses client private keys from PEM (unencrypted or encrypted PKCS#8, PKCS#1 RSA, SEC1 EC,
 * including traditional OpenSSL encryption) or raw DER PKCS#8.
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

  // The RSA algorithm identifier includes a NULL parameter in PKCS#8.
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
  // The EC algorithm identifier also needs the curve from the key.
  private static final byte[] EC_OID = {0x06, 0x07, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 2, 1
  };
  private static final byte[] VERSION_ZERO = {0x02, 0x01, 0x00};

  private PrivateKeys() {}

  private record PemBlock(String label, int start, int end, boolean encrypted) {}

  /** Reads a private key from raw file bytes (PEM or DER PKCS#8). */
  static PrivateKey parse(byte[] bytes, char[] passphrase) throws GeneralSecurityException {
    var block = findKeyBlock(bytes);
    if (block == null) {
      return decodePkcs8(bytes);
    }
    byte[] der = block.encrypted()
        ? decryptTraditional(Arrays.copyOfRange(bytes, block.start(), block.end()), passphrase)
        : decodePem(bytes, block.start(), block.end());
    try {
      return switch (block.label()) {
        case LABEL_PKCS8 -> decodePkcs8(der);
        case LABEL_PKCS8_ENC -> decodeEncryptedPkcs8(der, passphrase);
        case LABEL_RSA -> decodeRsa(der);
        case LABEL_EC -> decodeEc(der);
        default -> throw new GeneralSecurityException("Unsupported private key format.");
      };
    } finally {
      Arrays.fill(der, (byte) 0);
    }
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
        int header = text.indexOf("DEK-Info:", labelEnd);
        return new PemBlock(label, start, end + endMarker.length(), header >= 0 && header < end);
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

  // Decode a single unencrypted PEM block without making a String of the decrypted key.
  private static byte[] decodePem(byte[] bytes, int start, int end) {
    while (start < end && bytes[start] != '\n') {
      start++;
    }
    byte[] body = new byte[end - start];
    int length = 0;
    try {
      for (int i = start; i < end && bytes[i] != '-'; i++) {
        if (!Character.isWhitespace(bytes[i])) {
          body[length++] = bytes[i];
        }
      }
      var decoded = Base64.getDecoder().decode(ByteBuffer.wrap(body, 0, length));
      return decoded.array();
    } finally {
      Arrays.fill(body, (byte) 0);
    }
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

  // Traditional OpenSSL PEM uses a fixed legacy KDF. Leave this import format to JSch.
  private static byte[] decryptTraditional(byte[] pem, char[] passphrase)
      throws GeneralSecurityException {
    byte[] password = utf8Bytes(passphrase);
    KeyPair pair = null;
    try (var plain = new PlainPem(pem.length)) {
      pair = KeyPair.load(new JSch(), pem, null);
      if (!pair.isEncrypted() || !pair.decrypt(password)) {
        throw passphraseFailure(passphrase, null);
      }
      pair.writePrivateKey(plain);
      return plain.decode();
    } catch (JSchException e) {
      throw new GeneralSecurityException("Could not import the encrypted PEM private key.", e);
    } finally {
      Arrays.fill(password, (byte) 0);
      Arrays.fill(pem, (byte) 0);
      if (pair != null) {
        pair.dispose();
      }
    }
  }

  private static final class PlainPem extends ByteArrayOutputStream {
    PlainPem(int capacity) {
      super(capacity);
    }

    byte[] decode() {
      return decodePem(buf, 0, count);
    }

    @Override
    public void close() {
      Arrays.fill(buf, (byte) 0);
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

  // The context-specific tag zero identifies the curve parameters in SEC1.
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
