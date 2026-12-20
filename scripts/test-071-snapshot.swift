import Foundation
import SQLite3

@main struct SnapshotCheck {
    static func main() throws {
        let fm = FileManager.default
        let dir = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: dir) }
        let source = dir.appendingPathComponent("source.db")
        let output = dir.appendingPathComponent("export.db")
        var writer: OpaquePointer?
        var reader: OpaquePointer?
        defer { sqlite3_close(reader); sqlite3_close(writer) }
        precondition(sqlite3_open(source.path, &writer) == SQLITE_OK)
        func run(_ sql: String) { precondition(sqlite3_exec(writer, sql, nil, nil, nil) == SQLITE_OK) }
        run("PRAGMA journal_mode=WAL; PRAGMA wal_autocheckpoint=0; CREATE TABLE sample(id INTEGER); INSERT INTO sample VALUES(1);")
        precondition(sqlite3_open(source.path, &reader) == SQLITE_OK)
        precondition(sqlite3_exec(reader, "BEGIN; SELECT * FROM sample;", nil, nil, nil) == SQLITE_OK)
        run("INSERT INTO sample VALUES(2); BEGIN; INSERT INTO sample VALUES(3);")
        precondition(fm.fileExists(atPath: source.path + "-wal"))
        precondition(BackupSQLite.snapshot(source: source.path, destination: output))
        precondition(!BackupSQLite.snapshot(source: source.path, destination: source))
        precondition(!BackupSQLite.snapshot(source: dir.appendingPathComponent("missing.db").path, destination: output))
        var check: OpaquePointer?
        precondition(sqlite3_open_v2(output.absoluteString + "?immutable=1", &check, SQLITE_OPEN_READONLY | SQLITE_OPEN_URI, nil) == SQLITE_OK)
        var statement: OpaquePointer?
        precondition(sqlite3_prepare_v2(check, "SELECT COUNT(*) FROM sample", -1, &statement, nil) == SQLITE_OK)
        precondition(sqlite3_step(statement) == SQLITE_ROW && sqlite3_column_int(statement, 0) == 2)
        sqlite3_finalize(statement)
        sqlite3_close(check)
        run("ROLLBACK")
        print("WAL snapshot PASS")
    }
}
