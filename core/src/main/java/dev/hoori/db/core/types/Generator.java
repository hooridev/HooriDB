package dev.hoori.db.core.types;

import java.util.List;

/**
 * What declares tables and views in a programming language: a declaration per table or view, and
 * a property or field per column, of the type its {@link ValueType} is in that language. Each
 * language is an implementation of its own, with its own options, as {@link TypeScript}.
 */
public interface Generator {

  /** The language's name, as its users write it. */
  String language();

  /** The extension of a file of the language, without its dot. */
  String extension();

  /** The declarations of the tables and views in their order, as the text of a file. */
  String declare(List<TableType> tables);
}
