/**
 * Declarations of a schema's tables and views in a programming language, from the catalog: {@link
 * dev.hoori.db.core.types.Types} reads the tables with their columns, as {@link
 * dev.hoori.db.core.catalog.Column}s, and the comments of both, and each provider's {@link
 * dev.hoori.db.core.types.TypesDialect} names the {@link dev.hoori.db.core.types.ValueType} of its
 * columns' types, PostgreSQL's enumerations and domains and MySQL's {@code enum} with their values;
 * a {@link dev.hoori.db.core.types.Generator} per language writes them, {@link
 * dev.hoori.db.core.types.TypeScript} first. MongoDB has none, as a collection has no fixed
 * columns.
 */
package dev.hoori.db.core.types;
