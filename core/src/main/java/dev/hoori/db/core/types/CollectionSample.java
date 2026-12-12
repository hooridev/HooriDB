package dev.hoori.db.core.types;

import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.document.DocumentException;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import java.text.NumberFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * The types of a collection's documents, inferred from a sample read a batch at a time, as {@link
 * DocumentTypes} infers them: up to a number of documents chosen at random where the server can,
 * or all of them in their natural order, where no number is given or it covers the server's
 * estimate of the collection. What it sends is recorded as a read of the catalog, and a read-only
 * session lets it through, as it only reads. One call at a time; an interrupt cancels it.
 */
public final class CollectionSample {

  /** The documents read in one step, where the caller asks for no other number. */
  public static final int BATCH = 500;

  /**
   * How far a sample is.
   *
   * @param type the collection as inferred so far
   * @param read the documents read so far
   * @param of the documents it reads in all, as far as known: the number asked for, or the
   *     server's estimate where that is fewer or all are asked for; empty where neither is known
   * @param done whether it has read all it reads
   */
  public record Step(TableType type, long read, OptionalLong of, boolean done) {

    public Step {
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(of, "of");
    }
  }

  private final DocumentTypes types;
  private final OptionalLong estimate;
  private final OptionalLong of;
  private DocumentSession.Cursor cursor; // null once read to its end or closed

  private CollectionSample(
      DocumentTypes types, OptionalLong estimate, OptionalLong of, DocumentSession.Cursor cursor) {
    this.types = types;
    this.estimate = estimate;
    this.of = of;
    this.cursor = cursor;
  }

  /**
   * Opens the sample of the collection: of {@code size} documents, or of all where it is empty.
   *
   * @throws IllegalArgumentException where the size is not positive
   */
  public static CollectionSample open(
      DocumentSession session, Table collection, OptionalLong size, int batch)
      throws QueryException {
    if (size.isPresent() && size.getAsLong() <= 0) {
      throw new IllegalArgumentException(
          "A sample of " + size.getAsLong() + documents(size.getAsLong()));
    }
    var estimated = estimate(session, collection);
    boolean random =
        size.isPresent() && (estimated.isEmpty() || size.getAsLong() < estimated.getAsLong());
    var reads = total(size, estimated);
    try {
      var opened = session.sampleCursor(Purpose.CATALOG, collection, size.orElse(0), random, batch);
      return new CollectionSample(new DocumentTypes(collection), estimated, reads, opened);
    } catch (DocumentException e) {
      throw DocumentSession.query(e);
    }
  }

  // The server's estimate of the collection's documents, or none where it gives none: a sample
  // does not need it, only to choose at random and to say how far it is. A cancel or a lost
  // connection still ends the sample.
  private static OptionalLong estimate(DocumentSession session, Table collection)
      throws QueryException {
    try {
      return session.estimate(Purpose.CATALOG, collection);
    } catch (QueryException e) {
      if (e.failure() == QueryException.Failure.CANCELLED
          || e.failure() == QueryException.Failure.CONNECTION_LOST) {
        throw e;
      }
      return OptionalLong.empty();
    }
  }

  // What it reads in all: the fewer of the size and the estimate, as far as either is known.
  private static OptionalLong total(OptionalLong size, OptionalLong estimated) {
    if (size.isEmpty()) {
      return estimated;
    }
    if (estimated.isEmpty()) {
      return size;
    }
    return OptionalLong.of(Math.min(size.getAsLong(), estimated.getAsLong()));
  }

  /**
   * Reads up to {@code count} more documents and adds them to the types; at the end, none, and
   * the server's cursor is freed. The documents are dropped once they are added.
   */
  public Step next(int count) throws QueryException {
    if (cursor != null) {
      try {
        var documents = cursor.next(count);
        types.addAll(documents);
        if (documents.isEmpty() || !cursor.more()) {
          close();
        }
      } catch (DocumentException e) {
        throw failed(e);
      }
    }
    return step();
  }

  // The failure as a query reports it, with the cursor freed where it is left open.
  private QueryException failed(DocumentException e) {
    var failure = DocumentSession.query(e);
    try {
      close();
    } catch (QueryException left) {
      failure.addSuppressed(left);
    }
    return failure;
  }

  /** How far it is now. */
  public Step step() {
    long read = types.documents();
    boolean done = cursor == null;
    return new Step(types.type(comment(read, done)), read, done ? OptionalLong.of(read) : of, done);
  }

  /** Whether it has read all it reads, or was closed. */
  public boolean done() {
    return cursor == null;
  }

  /**
   * Frees the server's cursor where one is left, as {@link DocumentSession.Cursor#close} does;
   * what was read stays.
   */
  public void close() throws QueryException {
    var open = cursor;
    cursor = null;
    if (open != null) {
      try {
        open.close();
      } catch (DocumentException e) {
        throw DocumentSession.query(e);
      }
    }
  }

  private static String documents(long count) {
    return count == 1 ? " document" : " documents";
  }

  // What the declaration says of where its types come from.
  private String comment(long read, boolean done) {
    var format = NumberFormat.getIntegerInstance(Locale.US);
    var text = new StringBuilder();
    if (estimate.isPresent() && (read < estimate.getAsLong() || !done)) {
      long all = estimate.getAsLong();
      text.append("From a sample of ")
          .append(format.format(read))
          .append(" of about ")
          .append(format.format(all))
          .append(documents(all));
    } else {
      text.append("From ").append(format.format(read)).append(documents(read));
    }
    text.append('.');
    if (types.cut()) {
      text.append(" Fields past the first ")
          .append(format.format(DocumentTypes.MAX_FIELDS))
          .append(", or past ")
          .append(format.format(DocumentTypes.MAX_NAMES))
          .append(" names in all, are left out.");
    }
    return text.toString();
  }
}
