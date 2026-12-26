"""Pure typed snapshots and path gates for the synthetic reader fixture."""
TABLE_COLUMNS={
    "recipes":("id","name","note","is_builtin","created_at","updated_at"),
    "steps":("id","recipe_id","order_no","title","duration_sec","note"),
    "cooks":("id","recipe_id","label","status","created_at","finished_at"),
    "cook_steps":("id","cook_id","step_id","order_no","title","duration_sec","note","status","started_at","due_at","finished_at"),
}
TEXT_COLUMNS={"name","note","title","label","status"}
NULLABLE_COLUMNS={"finished_at","started_at","due_at"}
DB_FILES={"stoveside.db","stoveside.db-wal","stoveside.db-shm","stoveside-reader-fixture.tmp"}

def need(ok):
    if not ok:
        raise ValueError("reader fixture contract")

def table_info(columns):
    return [(i,c,"TEXT" if c in TEXT_COLUMNS else "INTEGER",
             0 if c in NULLABLE_COLUMNS else 1,None,1 if c=="id" else 0)
            for i,c in enumerate(columns)]

def typed_rows(con,table,columns):
    # Fixed internal table/column names only; identical numeric magnitudes
    # with distinct SQLite storage classes cannot compare equal.
    need(table in TABLE_COLUMNS or table=="sqlite_sequence")
    expected=TABLE_COLUMNS[table] if table in TABLE_COLUMNS else ("name","seq")
    need(columns==expected)
    order="id" if table in TABLE_COLUMNS else "name"
    tags=",".join("typeof("+c+")" for c in columns)
    result=[]
    for row in con.execute("SELECT "+",".join(columns)+","+tags+" FROM "+table+" ORDER BY "+order):
        need(len(result)<20 and len(row)==2*len(columns))
        values=row[:len(columns)]
        storage=row[len(columns):]
        cells=[]
        for c,v,t in zip(columns,values,storage):
            nonnull="text" if c in TEXT_COLUMNS else "integer"
            allowed={nonnull,"null"} if c in NULLABLE_COLUMNS else {nonnull}
            need(t in allowed)
            need(type(v) is {"text":str,"integer":int,"null":type(None)}[t])
            if table=="sqlite_sequence":
                need((c=="name" and v in TABLE_COLUMNS) or
                     (c=="seq" and v>=0))
            cells.append((t,v))
        result.append(tuple(cells))
    if table=="sqlite_sequence":
        need(len({r[0][1] for r in result})==len(result))
    return tuple(result)

def inspect_db(con):
    need(con.execute("PRAGMA integrity_check").fetchall()==[("ok",)])
    need(not con.execute("PRAGMA foreign_key_check").fetchall())
    names={r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    required=set(TABLE_COLUMNS)|{"sqlite_sequence","room_master_table"}
    need(required<=names and names<=required|{"android_metadata"})
    rows={}
    for table,columns in TABLE_COLUMNS.items():
        need(con.execute("PRAGMA table_info("+table+")").fetchall()==table_info(columns))
        rows[table]=typed_rows(con,table,columns)
    need(con.execute("PRAGMA table_info(sqlite_sequence)").fetchall()==
         [(0,"name","",0,None,0),(1,"seq","",0,None,0)])
    rows["sqlite_sequence"]=typed_rows(con,"sqlite_sequence",("name","seq"))
    return rows

def guard_clause(regular=(),absent=()):
    """Exact relative paths in the already verified private app directory."""
    need(type(regular) in (tuple,list) and type(absent) in (tuple,list))
    need(len(regular)==len(set(regular)) and len(absent)==len(set(absent)))
    need((set(regular)|set(absent))<=DB_FILES and not (set(regular)&set(absent)))
    checks=["test -d databases","test ! -L databases"]
    for name in regular:
        path="databases/"+name
        checks+=["test -f "+path,"test ! -L "+path]
    for name in absent:
        path="databases/"+name
        checks+=["test ! -e "+path,"test ! -L "+path]
    return " && ".join(checks)
