package dev.hoori.db.core.dialect;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.IntStream;

final class H2Syntax extends StandardSql {
  private static final Set<String> RESERVED = Words.words("""
      ALL AND ANY ARRAY AS ASYMMETRIC AUTHORIZATION BETWEEN CASE CAST CHECK CONSTRAINT CROSS
      CURRENT_CATALOG CURRENT_DATE CURRENT_PATH CURRENT_ROLE CURRENT_SCHEMA CURRENT_TIME
      CURRENT_TIMESTAMP CURRENT_USER DAY DEFAULT DISTINCT ELSE END EXCEPT EXISTS FALSE FETCH FOR
      FOREIGN FROM FULL GROUP HAVING HOUR IF IN INNER INTERSECT INTERVAL IS JOIN KEY LEFT LIKE
      LIMIT LOCALTIME LOCALTIMESTAMP MINUS MINUTE MONTH NATURAL NOT NULL OFFSET ON OR ORDER PRIMARY
      QUALIFY RIGHT ROW ROWNUM SECOND SELECT SESSION_USER SET SOME SYMMETRIC SYSTEM_USER TABLE TO
      TRUE UESCAPE UNION UNIQUE UNKNOWN USER USING VALUE VALUES WHEN WHERE WINDOW WITH YEAR _ROWID_
      """);
  private static final Set<String> OFFERED = Words.union(RESERVED, Words.TYPED, Words.words("""
      AGGREGATE ALIAS ANALYZE ASC AUTOCOMMIT AUTO_INCREMENT BACKUP BINARY BLOB CALL
      CACHED CHECKPOINT CLOB COLUMN CONSTANT CREATE CYCLE DATE DECFLOAT DESC DETERMINISTIC DOMAIN
      EXCLUSIVE FILTER GENERATED GEOMETRY HASH HELP IDENTITY ILIKE INTO JAVA_OBJECT LARGE LINKED MATCHED
      MATERIALIZED MEMORY MERGE NEXT OBJECT ONLY OUTER OVER OVERRIDING PASSWORD PLAN PUBLIC
      REFERENCES REFRESH REGEXP RESTART RUNSCRIPT SCRIPT SEQUENCE SHUTDOWN SYNONYM SYSTEM
      THEN TINYINT TOP UUID VARBINARY VARCHAR_IGNORECASE WITHOUT
      """));

  @Override
  public boolean fixedQuoting() {
    return true;
  }

  @Override
  public boolean hexLiterals() {
    return true;
  }

  @Override
  public boolean dollarQuotedStrings() {
    return true;
  }

  @Override
  public boolean taggedDollarQuotes() {
    return false;
  }

  @Override
  public boolean slashComments() {
    return true;
  }

  @Override
  public boolean nestedComments() {
    return true;
  }

  @Override
  public boolean backtickNames() {
    return true;
  }

  @Override
  public boolean numberedParameters() {
    return true;
  }

  @Override
  public boolean userVariables() {
    return true;
  }

  @Override
  public boolean caseSensitiveNames() {
    return true;
  }

  @Override
  public String foldName(String name) {
    return name.toUpperCase(Locale.ROOT);
  }

  @Override
  public Set<String> reservedWords() {
    return RESERVED;
  }

  @Override
  public Set<String> offeredWords() {
    return OFFERED;
  }

  @Override
  public Set<String> passwordWords() {
    return Set.of("PASSWORD", "SALT");
  }

  @Override
  public boolean aliasesInHaving() {
    return true;
  }

  @Override
  public boolean bareOffset() {
    return true;
  }

  @Override
  public boolean doubleColonCast() {
    return true;
  }

  @Override
  public List<String> valuesColumns(List<String> firstRow) {
    return IntStream.rangeClosed(1, firstRow.size()).mapToObj(i -> "C" + i).toList();
  }

  @Override
  public List<String> castTypes() {
    return List.of(
        "bigint",
        "binary",
        "blob",
        "boolean",
        "char",
        "clob",
        "date",
        "decfloat",
        "decimal",
        "double precision",
        "integer",
        "json",
        "numeric",
        "real",
        "smallint",
        "time",
        "time with time zone",
        "timestamp",
        "timestamp with time zone",
        "tinyint",
        "uuid",
        "varbinary",
        "varchar");
  }
}
