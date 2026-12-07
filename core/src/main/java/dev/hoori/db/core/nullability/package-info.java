/**
 * Finds nullable columns of SQL tables that hold no {@code NULL} values, working from cheap
 * metadata checks (catalog, foreign keys, statistics, usable indexes, and a small sample probe) to
 * at most one single-pass scan per table.
 */
package dev.hoori.db.core.nullability;
