package dev.hoori.db.core.document.mongo;

import com.mongodb.ClientSessionOptions;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoCredential;
import com.mongodb.MongoException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.MongoSecurityException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoSocketOpenException;
import com.mongodb.MongoSocketReadTimeoutException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.connection.ClusterConnectionMode;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentClient;
import dev.hoori.db.core.document.DocumentException;
import dev.hoori.db.core.document.DocumentException.Kind;
import dev.hoori.db.core.document.Target;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import org.bson.BsonArray;
import org.bson.BsonBinary;
import org.bson.BsonBinaryReader;
import org.bson.BsonBoolean;
import org.bson.BsonDateTime;
import org.bson.BsonDbPointer;
import org.bson.BsonDecimal128;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonJavaScript;
import org.bson.BsonJavaScriptWithScope;
import org.bson.BsonMaxKey;
import org.bson.BsonMinKey;
import org.bson.BsonNull;
import org.bson.BsonObjectId;
import org.bson.BsonReader;
import org.bson.BsonRegularExpression;
import org.bson.BsonString;
import org.bson.BsonSymbol;
import org.bson.BsonTimestamp;
import org.bson.BsonType;
import org.bson.BsonUndefined;
import org.bson.BsonValue;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonValueCodec;
import org.bson.codecs.DecoderContext;
import org.bson.io.ByteBufferBsonInput;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;

/**
 * What {@link MongoBridge} does with the MongoDB Java driver, apart from it, so that the bridge
 * loads and links without the driver's classes and this class only once it connects.
 */
final class Mongo {

  private Mongo() {}

  static DocumentClient connect(Target target, char[] password) throws DocumentException {
    var settings = settings(target);
    if (!target.user().isEmpty()) {
      settings.credential(
          MongoCredential.createCredential(target.user(), target.authDatabase(), password.clone()));
    }
    boolean tls = target.tls() != Tls.OFF;
    MongoClient client;
    try {
      client = MongoClients.create(settings.build());
    } catch (RuntimeException e) {
      throw failure(e, tls);
    }
    try {
      var session = client.startSession(
          ClientSessionOptions.builder().causallyConsistent(false).build());
      return new Client(client, session, tls);
    } catch (RuntimeException e) {
      client.close();
      throw failure(e, tls);
    }
  }

  /** How the client reaches the target, without the login. */
  static MongoClientSettings.Builder settings(Target target) {
    var timeout = target.timeout().toMillis();
    return MongoClientSettings.builder()
        .applicationName("HooriDB")
        .applyToClusterSettings(cluster -> {
          // The driver lowercases a name in the JVM's locale, which in Turkish turns I into a
          // dotless ı: in the root locale here first.
          var host = target.host().toLowerCase(Locale.ROOT);
          if (target.srv()) {
            // The servers the record lists, as mongodb+srv:// finds them. shortcut: the options
            // of its TXT record (replicaSet, loadBalanced) are not read, as discovery finds the
            // set; read them once a cluster needs one.
            // Without the root's dot, which the driver counts as a label: of "example.net." it
            // takes ".net" for the domain the servers' names must end in, and refuses that.
            var name = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
            cluster.srvHost(name).mode(ClusterConnectionMode.MULTIPLE);
          } else {
            // As the shell connects to one host: to that server alone, also to a member of a
            // replica set whose other members are known by names that do not resolve here.
            cluster
                .hosts(List.of(new ServerAddress(host, target.port())))
                .mode(ClusterConnectionMode.SINGLE);
          }
          cluster.serverSelectionTimeout(timeout, TimeUnit.MILLISECONDS);
        })
        .applyToSocketSettings(socket -> {
          socket.connectTimeout((int) timeout, TimeUnit.MILLISECONDS);
          if (target.socksHost() != null) {
            socket.applyToProxySettings(
                proxy -> proxy.host(target.socksHost()).port(target.socksPort()));
          }
        })
        .applyToSslSettings(ssl -> {
          ssl.enabled(target.tls() != Tls.OFF);
          if (target.sslContext() != null) {
            ssl.context(target.sslContext());
          }
          if (target.tls() == Tls.ENCRYPTED) {
            ssl.invalidHostNameAllowed(true);
          }
        });
  }

  private record Client(MongoClient client, ClientSession session, boolean tls)
      implements DocumentClient {

    @Override
    public Document command(String database, Document command) throws DocumentException {
      if (Thread.currentThread().isInterrupted()) {
        throw DocumentException.of(Kind.CANCELLED, "");
      }
      try {
        var reply = client
            .getDatabase(database)
            .runCommand(session, document(command), RawBsonDocument.class);
        return document(reply);
      } catch (RuntimeException e) {
        throw failure(e, tls);
      }
    }

    @Override
    public void close() {
      try {
        session.close();
      } catch (RuntimeException _) {
        // Ended with the client either way.
      }
      client.close();
    }
  }

  /** What the driver threw, as core's failure. */
  static DocumentException failure(RuntimeException e) {
    return failure(e, false);
  }

  static DocumentException failure(RuntimeException e, boolean tls) {
    var detail = e.getMessage() == null ? "" : e.getMessage();
    if (e instanceof MongoInterruptedException || Thread.currentThread().isInterrupted()) {
      return DocumentException.of(Kind.CANCELLED, "");
    }
    if (e instanceof MongoCommandException c) {
      return DocumentException.server(c.getErrorCode(), c.getErrorCodeName(), c.getErrorMessage());
    }
    if (e instanceof MongoSecurityException) {
      return DocumentException.of(Kind.LOGIN_REFUSED, causes(e));
    }
    if (e instanceof MongoTimeoutException) {
      // Server selection gave up; the monitor's last failure says why, in the message.
      return DocumentException.of(kind(e, detail, tls), detail);
    }
    if (e instanceof MongoSocketReadTimeoutException) {
      return DocumentException.of(Kind.TIMED_OUT, detail);
    }
    if (e instanceof MongoSocketOpenException) {
      return DocumentException.of(kind(e, detail, tls), causes(e));
    }
    if (e instanceof MongoSocketException) {
      return DocumentException.of(Kind.CONNECTION_LOST, causes(e));
    }
    if (e instanceof IllegalStateException && detail.contains("open")) {
      return DocumentException.of(Kind.CANCELLED, "The client was closed");
    }
    if (e instanceof MongoException m && m.getCode() > 0) {
      return DocumentException.server(m.getCode(), "", detail);
    }
    return DocumentException.of(Kind.OTHER, detail);
  }

  // Why a server could not be reached, from the causes, or the words that say them.
  private static Kind kind(Throwable thrown, String detail, boolean tls) {
    var chain = chain(thrown);
    // A certificate refused is one also inside the handshake's failure that wraps it.
    if (chain.stream().anyMatch(Mongo::certificate)) {
      return Kind.CERTIFICATE_REJECTED;
    }
    for (var t : chain) {
      var kind = cause(t);
      if (kind != null) {
        return kind;
      }
    }
    return words(detail, tls);
  }

  private static boolean certificate(Throwable t) {
    return t instanceof CertificateException
        || t instanceof CertPathValidatorException
        || t instanceof CertPathBuilderException
        || t instanceof SSLPeerUnverifiedException;
  }

  // Why a server could not be reached, as one cause says it, or null where it says nothing.
  private static Kind cause(Throwable t) {
    return switch (t) {
      case MongoSecurityException _ -> Kind.LOGIN_REFUSED;
      case SSLException _ -> Kind.TLS_UNAVAILABLE;
      case UnknownHostException _, ConnectException _, NoRouteToHostException _ -> Kind.UNREACHABLE;
      case SocketTimeoutException _ -> Kind.TIMED_OUT;
      default -> null;
    };
  }

  // A timeout of server selection names the monitor's failure only in its words.
  private static Kind words(String detail, boolean tls) {
    if (detail.contains("MongoSecurityException")) {
      return Kind.LOGIN_REFUSED;
    }
    if (detail.contains("PKIX")
        || detail.contains("CertPath")
        || detail.contains("certificate")
        || detail.contains("subject alternative")
        || detail.contains("SSLPeerUnverifiedException")
        || tls && detail.contains("Prematurely reached end of stream")) {
      return Kind.CERTIFICATE_REJECTED;
    }
    if (detail.contains("SSLException") || detail.contains("SSLHandshakeException")) {
      return Kind.TLS_UNAVAILABLE;
    }
    if (detail.contains("UnknownHostException")
        || detail.contains("Connection refused")
        || detail.contains("ConnectException")
        || detail.contains("MongoSocksProxyException")) {
      return Kind.UNREACHABLE;
    }
    return Kind.TIMED_OUT;
  }

  private static String causes(Throwable thrown) {
    var words = new ArrayList<String>();
    for (var t : chain(thrown)) {
      if (t.getMessage() != null && !t.getMessage().isBlank() && !words.contains(t.getMessage())) {
        words.add(t.getMessage());
      }
    }
    return String.join(": ", words);
  }

  // The throwable and its causes, at most 32 of them.
  private static List<Throwable> chain(Throwable thrown) {
    var chain = new ArrayList<Throwable>();
    for (var t = thrown; t != null && chain.size() < 32; t = t.getCause()) {
      chain.add(t);
    }
    return chain;
  }

  /** Core's document as the driver's. */
  static BsonDocument document(Document document) {
    var bson = new BsonDocument();
    for (var entry : document.entries()) {
      bson.append(entry.name(), value(entry.value()));
    }
    return bson;
  }

  static BsonValue value(Object value) {
    return switch (value) {
      case null -> BsonNull.VALUE;
      case Boolean b -> BsonBoolean.valueOf(b);
      case Integer n -> new BsonInt32(n);
      case Long n -> new BsonInt64(n);
      case Double n -> new BsonDouble(n);
      case Bson.Decimal128 n -> new BsonDecimal128(Decimal128.parse(n.text()));
      case String s -> new BsonString(s);
      case Instant i -> new BsonDateTime(i.toEpochMilli());
      case Bson.ObjectId id -> new BsonObjectId(new ObjectId(id.hex()));
      case Bson.Binary b -> new BsonBinary((byte) b.subtype(), b.bytes());
      case Bson.Timestamp(var seconds, var increment) ->
        new BsonTimestamp((int) seconds, (int) increment);
      case Bson.Regex(var pattern, var options) -> new BsonRegularExpression(pattern, options);
      case Bson.Code(var code, var scope) ->
        scope == null
            ? new BsonJavaScript(code)
            : new BsonJavaScriptWithScope(code, document(scope));
      case Bson.Symbol(var symbol) -> new BsonSymbol(symbol);
      case Bson.DbPointer(var namespace, var id) ->
        new BsonDbPointer(namespace, new ObjectId(id.hex()));
      case Bson.Special s ->
        switch (s) {
          case MIN_KEY -> new BsonMinKey();
          case MAX_KEY -> new BsonMaxKey();
          case UNDEFINED -> new BsonUndefined();
        };
      case Document d -> document(d);
      case List<?> list -> {
        var array = new BsonArray();
        for (var item : list) {
          array.add(value(item));
        }
        yield array;
      }
      default -> throw new IllegalArgumentException("Not a value of a document");
    };
  }

  private static final BsonValueCodec BSON_VALUE = new BsonValueCodec();
  private static final DecoderContext DECODER = DecoderContext.builder().build();

  /** The driver's raw BSON document as core's, keeping duplicate field names in their order. */
  static Document document(RawBsonDocument raw) {
    try (var reader = new BsonBinaryReader(new ByteBufferBsonInput(raw.getByteBuffer()))) {
      return readDocument(reader);
    }
  }

  private static Document readDocument(BsonReader reader) {
    reader.readStartDocument();
    var entries = new ArrayList<Document.Entry>();
    while (reader.readBsonType() != BsonType.END_OF_DOCUMENT) {
      var name = reader.readName();
      entries.add(new Document.Entry(name, readValue(reader)));
    }
    reader.readEndDocument();
    return new Document(entries);
  }

  private static Object readValue(BsonReader reader) {
    return switch (reader.getCurrentBsonType()) {
      case DOCUMENT -> readDocument(reader);
      case ARRAY -> {
        reader.readStartArray();
        var items = new ArrayList<Object>();
        while (reader.readBsonType() != BsonType.END_OF_DOCUMENT) {
          items.add(readValue(reader));
        }
        reader.readEndArray();
        yield Document.array(items);
      }
      case JAVASCRIPT_WITH_SCOPE ->
        new Bson.Code(reader.readJavaScriptWithScope(), readDocument(reader));
      default -> value(BSON_VALUE.decode(reader, DECODER));
    };
  }

  private static Object value(BsonValue value) {
    return switch (value.getBsonType()) {
      case DOUBLE -> value.asDouble().getValue();
      case STRING -> value.asString().getValue();
      case BINARY -> {
        var binary = value.asBinary();
        yield new Bson.Binary(binary.getType() & 0xff, binary.getData());
      }
      case UNDEFINED -> Bson.Special.UNDEFINED;
      case OBJECT_ID -> Bson.ObjectId.of(value.asObjectId().getValue().toByteArray());
      case BOOLEAN -> value.asBoolean().getValue();
      case DATE_TIME -> Instant.ofEpochMilli(value.asDateTime().getValue());
      case NULL -> null;
      case REGULAR_EXPRESSION -> {
        var regex = value.asRegularExpression();
        yield new Bson.Regex(regex.getPattern(), regex.getOptions());
      }
      case DB_POINTER -> {
        var pointer = value.asDBPointer();
        yield new Bson.DbPointer(
            pointer.getNamespace(), Bson.ObjectId.of(pointer.getId().toByteArray()));
      }
      case JAVASCRIPT -> new Bson.Code(value.asJavaScript().getCode(), null);
      case SYMBOL -> new Bson.Symbol(value.asSymbol().getSymbol());
      case INT32 -> value.asInt32().getValue();
      case TIMESTAMP -> {
        var timestamp = value.asTimestamp();
        yield new Bson.Timestamp(
            Integer.toUnsignedLong(timestamp.getTime()),
            Integer.toUnsignedLong(timestamp.getInc()));
      }
      case INT64 -> value.asInt64().getValue();
      case DECIMAL128 -> new Bson.Decimal128(value.asDecimal128().getValue().toString());
      case MIN_KEY -> Bson.Special.MIN_KEY;
      case MAX_KEY -> Bson.Special.MAX_KEY;
      case DOCUMENT, ARRAY, JAVASCRIPT_WITH_SCOPE, END_OF_DOCUMENT ->
        throw new IllegalArgumentException("Not a scalar value: " + value.getBsonType());
    };
  }
}
