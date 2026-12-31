"""Host-only validation of a synthetic old-app-generated snapshot.
No schema reconstruction, no guest access, no signing. Caller supplies owned files.
"""
import hashlib, json, sqlite3, stat, time, re, xml.etree.ElementTree as ET
from pathlib import Path
from contextlib import closing

MAX=8*1024*1024
TABLES=("recipes","steps","cooks","cook_steps")
TYPES={
 "recipes": ("INTEGER","TEXT","TEXT","INTEGER","INTEGER","INTEGER"),
 "steps": ("INTEGER","INTEGER","INTEGER","TEXT","INTEGER","TEXT"),
 "cooks": ("INTEGER","INTEGER","TEXT","TEXT","INTEGER","INTEGER"),
 "cook_steps": ("INTEGER","INTEGER","INTEGER","INTEGER","TEXT","INTEGER","TEXT","TEXT","INTEGER","INTEGER","INTEGER")}
NULLS={"recipes":set(),"steps":set(),"cooks":{5},"cook_steps":{8,9,10}}
FKEY={"recipes":[],"steps":[("recipes","recipe_id","id","NO ACTION","CASCADE","NONE")],
      "cooks":[("recipes","recipe_id","id","NO ACTION","CASCADE","NONE")],
      "cook_steps":[("cooks","cook_id","id","NO ACTION","CASCADE","NONE")]}
INDEX={"recipes":[], "steps":[(0,("recipe_id",)),(1,("recipe_id","order_no"))],
       "cooks":[(0,("recipe_id",)),(0,("status",))],
       "cook_steps":[(0,("cook_id",)),(1,("cook_id","order_no"))]}
class Hold(Exception): pass
def need(ok, stage):
    if not ok: raise Hold(stage)
def digest(b): return hashlib.sha256(b).hexdigest()
def canonical(o): return json.dumps(o,ensure_ascii=False,sort_keys=True,separators=(",",":")).encode()
def read_fixed(p, cap=MAX):
    p=Path(p); before=p.lstat()
    need(stat.S_ISREG(before.st_mode) and before.st_size<=cap and before.st_nlink==1,"HOST_FILE")
    with p.open("rb") as f: b=f.read(cap+1)
    after=p.lstat()
    need((before.st_dev,before.st_ino,before.st_mode,before.st_nlink,before.st_size,before.st_mtime_ns,before.st_ctime_ns)==(after.st_dev,after.st_ino,after.st_mode,after.st_nlink,after.st_size,after.st_mtime_ns,after.st_ctime_ns) and len(b)==before.st_size,"HOST_FILE_DRIFT")
    return b
def put_new(p,b):
    with Path(p).open("xb") as f: f.write(b)
def preference(raw):
    if raw is None: return {}
    need(len(raw)<=4096 and b"<!DOCTYPE" not in raw and b"<!ENTITY" not in raw,"PREF_XML")
    root=ET.fromstring(raw)
    need(root.tag=="map" and not root.attrib and len(root)<=2,"PREF_XML")
    result={}
    for n in root:
        need(n.tag=="string" and set(n.attrib)=={"name"} and len(n)==0 and n.attrib["name"] not in result,"PREF_ENTRY")
        result[n.attrib["name"]]=n.text
    need(set(result)<={"lang","alarm_mode"},"PREF_KEYS")
    return result
def quoted_ident(name):
    need(isinstance(name,str) and name and len(name)<128 and all(c.isalnum() or c=="_" for c in name),"SCHEMA_IDENT")
    return '"'+name+'"'
def sequence_rows(sequence):
    need(len(sequence)<=4 and all(type(n) is str and n in TABLES and nt=="text" and type(v) is int and v>0 and vt=="integer" for n,v,nt,vt in sequence),"DB_SEQUENCE_TYPE")
    need(len({n for n,_,_,_ in sequence})==len(sequence),"DB_SEQUENCE_DUPLICATE")
    return [[n,v] for n,v,_,_ in sequence]
def snapshot(conn, fixture):
    need(conn.execute("PRAGMA user_version").fetchall()==[(1,)],"DB_VERSION")
    need(conn.execute("PRAGMA quick_check(1)").fetchall()==[("ok",)],"DB_INTEGRITY")
    need(conn.execute("PRAGMA foreign_key_check").fetchmany(2)==[],"DB_FOREIGN")
    schema=conn.execute("SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name").fetchmany(65)
    need(len(schema)<=64,"DB_SCHEMA_LIMIT")
    names={n for t,n,_,_ in schema if t=="table"}
    core=set(TABLES)|{"sqlite_sequence","room_master_table"}
    need(names in (core,core|{"android_metadata"}),"DB_TABLES")
    # Framework SQLite may own android_metadata. Preserve exact typed locale
    # if present; never create/change it or accept another auxiliary table.
    metadata=[]
    if "android_metadata" in names:
        info=conn.execute("PRAGMA table_info(android_metadata)").fetchall()
        need(info==[(0,"locale","TEXT",0,None,0)],"ANDROID_METADATA_SCHEMA")
        metadata=conn.execute("SELECT locale FROM android_metadata").fetchmany(3)
        need(len(metadata)==1 and type(metadata[0][0]) is str and re.fullmatch(r"[A-Za-z0-9_@.-]{1,128}",metadata[0][0]),"ANDROID_METADATA_VALUE")
    room=conn.execute("SELECT id,identity_hash FROM room_master_table ORDER BY id").fetchmany(3)
    need(len(room)==1 and type(room[0][0]) is int and room[0][0]==42 and isinstance(room[0][1],str) and len(room[0][1])==32 and all(c in "0123456789abcdef" for c in room[0][1]),"ROOM_ID")
    out={"schema":schema,"room":room,"android_metadata":metadata,"rows":{},"info":{},"foreign":{},"index":{}}
    for table in TABLES:
        q=quoted_ident(table)
        info=conn.execute("PRAGMA table_info("+q+")").fetchall()
        cols=fixture["seed"][table]["columns"]
        need(len(info)==len(cols),"DB_COLUMNS")
        need([tuple(x[:4])+tuple(x[5:]) for x in info]==[(i,name,TYPES[table][i],int(i not in NULLS[table]),int(i==0)) for i,name in enumerate(cols)],"DB_COLUMN_CONTRACT")
        stmt=[sql for typ,n,_,sql in schema if typ=="table" and n==table]
        need(len(stmt)==1 and "AUTOINCREMENT" in stmt[0].upper(),"DB_AUTOINCREMENT")
        fk=conn.execute("PRAGMA foreign_key_list("+q+")").fetchall()
        need(sorted(tuple(x[2:]) for x in fk)==sorted(FKEY[table]),"DB_FK_CONTRACT")
        indices=[]
        for x in conn.execute("PRAGMA index_list("+q+")").fetchall():
            need(len(x)==5 and x[3]=="c" and x[4]==0,"DB_INDEX_CONTRACT")
            ix=conn.execute("PRAGMA index_info("+quoted_ident(x[1])+")").fetchall()
            indices.append((x[2],tuple(y[2] for y in ix)))
        need(sorted(indices)==sorted(INDEX[table]),"DB_INDEX_CONTRACT")
        rows=conn.execute("SELECT * FROM "+q+" ORDER BY id").fetchmany(257)
        need(len(rows)<=256,"DB_ROW_BOUND")
        for row in rows:
            need(len(row)==len(cols),"DB_ROW_COLUMNS")
            for i,v in enumerate(row):
                need((v is None and i in NULLS[table]) or
                     (type(v) is int if TYPES[table][i]=="INTEGER" else type(v) is str and len(v)<=65536),"DB_ROW_TYPE")
        out["rows"][table]=[list(x) for x in rows]
        out["info"][table]=info;out["foreign"][table]=fk;out["index"][table]=sorted(indices)
    out["sequence"]=sequence_rows(conn.execute("SELECT name,seq,typeof(name),typeof(seq) FROM sqlite_sequence ORDER BY name").fetchmany(6))
    return out
def open_read(p):
    return sqlite3.connect(Path(p).resolve().as_uri()+"?mode=ro",uri=True,timeout=3)
def materialize(dir, files):
    dir=Path(dir);dir.mkdir(mode=0o700)
    need(set(files)<={"stoveside.db","stoveside.db-wal","stoveside.db-shm"} and "stoveside.db" in files,"DB_FILE_SET")
    need(files["stoveside.db"][:16]==b"SQLite format 3\x00","DB_HEADER")
    for k,b in files.items():
        need(type(b) is bytes and len(b)<=MAX,"DB_FILE_BOUND")
        put_new(dir/k,b)
    # Independent host-only materialization permits SQLite to update SHM in
    # this copy; original guest bytes are never changed by the host.
    return dir/"stoveside.db"
def verify_fixture(s, fixture, *,postwrite=False):
    expected={n:[list(x) for x in fixture["seed"][n]["rows"]] for n in TABLES}
    if postwrite:
        p=fixture["expected"]["postwritePreferred"]
        hits=[x for x in expected[p["table"]] if x[0]==p["id"]]
        need(len(hits)==1,"POST_FIXTURE")
        i=fixture["seed"][p["table"]]["columns"].index(p["column"])
        need(hits[0][i]==p["before"],"POST_FIXTURE")
        hits[0][i]=p["after"]
    need(s["rows"]==expected and s["sequence"]==fixture["expected"]["sqliteSequence"],"TYPED_FIXTURE")
def structure(s): return {k:v for k,v in s.items() if k not in ("rows","sequence")}
def make_seed(old_path,new_path,fixture):
    new_path=Path(new_path)
    need(not new_path.exists() and not new_path.is_symlink(),"CLONE_EXISTS")
    with closing(open_read(old_path)) as source:
        baseline=snapshot(source,fixture)
        need(all(not x for x in baseline["rows"].values()) and baseline["sequence"]==[],"OLD_NOT_EMPTY")
        # Explicit exclusive host file creation, SQLite opens this owned path only.
        put_new(new_path,b"")
        with closing(sqlite3.connect(new_path,timeout=3)) as clone:
            deadline=time.monotonic()+10
            def bounded_backup(status,remaining,total):
                need(time.monotonic()<deadline and 0<=remaining<=total<=16384,"CLONE_BACKUP_BOUND")
            source.backup(clone,pages=64,sleep=0.01,progress=bounded_backup)
            clone.execute("PRAGMA foreign_keys=ON")
            need(clone.execute("PRAGMA foreign_keys").fetchall()==[(1,)],"SEED_FK")
            clone.execute("BEGIN IMMEDIATE")
            try:
                for table in TABLES:
                    cols=fixture["seed"][table]["columns"]
                    sql="INSERT INTO "+quoted_ident(table)+"("+",".join(quoted_ident(c) for c in cols)+") VALUES("+",".join("?" for _ in cols)+")"
                    clone.executemany(sql,fixture["seed"][table]["rows"])
                clone.commit()
            except BaseException:
                clone.rollback();raise
            seeded=snapshot(clone,fixture)
            verify_fixture(seeded,fixture)
            need(structure(seeded)==structure(baseline),"SEED_STRUCTURE")
            mode=clone.execute("PRAGMA journal_mode").fetchone()[0]
            if mode=="wal":
                check=clone.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
                need(check[0]==0 and check[1]==check[2],"CLONE_WAL")
            need(clone.execute("PRAGMA journal_mode=DELETE").fetchone()==("delete",),"CLONE_MODE")
    for suffix in ("-wal","-shm","-journal"):
        p=Path(str(new_path)+suffix)
        need(not p.exists() and not p.is_symlink(),"CLONE_SIDECAR")
    with closing(open_read(new_path)) as c:
        final=snapshot(c,fixture)
    need(final==seeded,"CLONE_READBACK")
    raw=read_fixed(new_path);need(raw[:16]==b"SQLite format 3\x00","CLONE_HEADER")
    return baseline,final,raw

def sequence_self_test():
    # In-memory synthetic SQLite metadata only; no old APK or Android claim.
    with closing(sqlite3.connect(":memory:")) as c:
        c.execute("CREATE TABLE recipes(id INTEGER PRIMARY KEY AUTOINCREMENT)")
        c.execute("INSERT INTO recipes(id) VALUES(102)")
        def get():
            return sequence_rows(c.execute("SELECT name,seq,typeof(name),typeof(seq) FROM sqlite_sequence ORDER BY name").fetchmany(6))
        assert get()==[["recipes",102]]
        for v in (102.0,"102",0,-1,None):
            c.execute("UPDATE sqlite_sequence SET seq=?",(v,))
            try:get()
            except Hold:pass
            else:raise AssertionError("sequence type")
        c.execute("UPDATE sqlite_sequence SET seq=102")
        c.execute("INSERT INTO sqlite_sequence(name,seq) VALUES('recipes',103)")
        try:get()
        except Hold:pass
        else:raise AssertionError("duplicate sequence")
        c.execute("DELETE FROM sqlite_sequence")
        c.execute("INSERT INTO sqlite_sequence(name,seq) VALUES('unknown',1)")
        try:get()
        except Hold:pass
        else:raise AssertionError("unknown sequence")
    print("STOVE_DIRECT_UPGRADE_SEQUENCE_SYNTHETIC=PASS",flush=True)
