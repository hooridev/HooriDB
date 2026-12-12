package dev.hoori.db.app;

import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.ConnectionProfile;
import java.util.UUID;

/**
 * The dialogs of the main window that are open, a part of the state: one at a time, each null or
 * false while closed. Only the app's thread uses it.
 */
final class Dialogs {

  ConnectionDialog dialog; // the connection's, null while closed
  ConnectionProfile deleting; // the connection the delete dialog asks about, or null
  FolderDialog folderDialog; // a folder's name or the question before its delete; null while closed
  QueryDialog queryDialog; // a query's name, save or delete dialog; null while closed
  DataExportDialog dataExport; // Export data…, null while closed
  TableDialog table; // Edit table…, null while closed
  ImportDialog importing; // Import data…, null while closed
  UUID placing; // the folder the new connection's dialog puts it in, or null for the top
  boolean about; // whether the About dialog is open
  FileRunDialog fileRun; // Run SQL file, shown or hidden while its file runs; null while closed
  ExportDialog export; // Export to SQL, null while closed
  // The modeless settings window, null while closed; not a modal dialog, so anyOpen() skips it.
  SettingsWindow settings;

  /** Whether a dialog is open, which an act that opens one must not replace. */
  boolean anyOpen() {
    return export != null || blocksCatalog();
  }

  /** Export to SQL waits behind catalog questions. The other main dialogs take precedence. */
  boolean blocksCatalog() {
    return dialog != null
        || deleting != null
        || folderDialog != null
        || queryDialog != null
        || about
        || fileRun != null && fileRun.shown()
        || dataExport != null
        || table != null
        || importing != null;
  }

  void editTable(State s, UUID id, Table target) {
    if (!anyOpen()) TableDialog.open(s, id, target);
  }

  /** Ends the sessions of the dialogs that have one, of the connection or of all where null. */
  void end(State s, UUID id) {
    if (dataExport != null && (id == null || dataExport.id.equals(id))) {
      dataExport.end(s);
    }
    if (table != null && (id == null || table.id.equals(id))) {
      table.close(s);
    }
    if (importing != null && (id == null || importing.id.equals(id))) {
      importing.end(s);
    }
  }
}
