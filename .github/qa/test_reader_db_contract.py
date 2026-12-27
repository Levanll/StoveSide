"""Local synthetic negative controls, no device or user data."""
import sqlite3
import subprocess
import tempfile
import unittest
from pathlib import Path
from reader_db_contract import TABLE_COLUMNS, inspect_db, table_info, guard_clause

def fixture():
    db=sqlite3.connect(":memory:")
    for table,columns in TABLE_COLUMNS.items():
        declarations=[]
        for _,name,sqltype,nonnull,_,pk in table_info(columns):
            declarations.append(name+" "+sqltype+(" PRIMARY KEY AUTOINCREMENT" if pk else "")+
                                (" NOT NULL" if nonnull else ""))
        db.execute("CREATE TABLE "+table+"("+",".join(declarations)+")")
    db.execute("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
    db.execute("INSERT INTO recipes VALUES(1,'A','',0,1,1)")
    db.execute("INSERT INTO steps VALUES(1,1,0,'Step',1,'')")
    return db

class ReaderContractTest(unittest.TestCase):
    def test_strict_storage_classes_and_sequence(self):
        db=fixture()
        try:
            before=inspect_db(db)
            self.assertEqual(before["steps"][0][4],("integer",1))
            self.assertIn((("text","recipes"),("integer",1)),before["sqlite_sequence"])
            db.execute("UPDATE sqlite_sequence SET seq=1.0 WHERE name='recipes'")
            self.assertEqual(db.execute("SELECT typeof(seq) FROM sqlite_sequence WHERE name='recipes'").fetchone(),("real",))
            with self.assertRaises(ValueError): inspect_db(db)
        finally:
            db.close()

    def test_real_in_integer_affinity_rejected(self):
        db=fixture()
        try:
            db.execute("UPDATE steps SET duration_sec=1.5 WHERE id=1")
            with self.assertRaises(ValueError): inspect_db(db)
        finally:
            db.close()

    def test_schema_row_drift_rejected(self):
        db=fixture()
        try:
            db.execute("ALTER TABLE steps ADD COLUMN unexpected TEXT")
            with self.assertRaises(ValueError): inspect_db(db)
        finally:
            db.close()

    def test_ordinary_and_symlink_paths(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            db=root/"databases"; db.mkdir()
            main=db/"stoveside.db"; main.touch()
            scratch="stoveside-reader-fixture.tmp"
            expr=guard_clause(("stoveside.db",),(scratch,))
            def passes():
                return subprocess.run(["sh","-c",expr],cwd=root,capture_output=True,check=False).returncode==0
            self.assertTrue(passes())
            main.unlink(); main.symlink_to(root/"other")
            (root/"other").touch()
            self.assertFalse(passes())
            main.unlink(); main.touch()
            (db/scratch).symlink_to(root/"missing")
            self.assertFalse(passes())
            (db/scratch).unlink()
            db.rename(root/"actual")
            db.symlink_to(root/"actual",target_is_directory=True)
            self.assertFalse(passes())
            with self.assertRaises(ValueError): guard_clause(("../x",),())
            with self.assertRaises(ValueError): guard_clause(("stoveside.db",),("stoveside.db",))

if __name__=="__main__":
    unittest.main()
