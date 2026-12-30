"""Read-only bounded categorical old Cooking navigation structure; no action locator."""
import xml.etree.ElementTree as ET
import re
PKG="cn.levanll.stoveside"
MAX_UI=256*1024
MAX_NODES=1500
ACTION_FLAGS=("clickable","focusable","long-clickable","checkable","scrollable","focused")
CANONICAL_FLAGS=("enabled","selected")+ACTION_FLAGS
LABELS=frozenset(("在煮","食谱","设置","在煮的东西","先建一份食谱，再开火"))
SYNTHETIC_VALUES=frozenset()
DUMP_PREFIX=b"<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>"
DUMP_SUFFIX=(b"UI hierchary dumped to: /dev/tty\n",b"UI hierchary dumped to: /dev/tty\r\n")
class Hold(Exception): pass

def require(ok, label):
    if not ok:
        raise Hold(label)

def strict_bounds(node):
    raw = node.get("bounds", "")
    match = re.fullmatch(r"\[([0-9]{1,4}),([0-9]{1,4})\]\[([0-9]{1,4}),([0-9]{1,4})\]", raw)
    if match is None:
        return None
    box = tuple(map(int, match.groups()))
    x1, y1, x2, y2 = box
    return box if 0 <= x1 < x2 <= 4096 and 0 <= y1 < y2 <= 4096 else None

def encloses(outer, inner):
    return outer is not None and inner is not None and outer[0] <= inner[0] < inner[2] <= outer[2] and outer[1] <= inner[1] < inner[3] <= outer[3]

def dump_envelope(raw):
    require(type(raw) is bytes and 0<len(raw)<=MAX_UI,"UI_BOUND")
    matches=[suffix for suffix in DUMP_SUFFIX if raw.endswith(suffix)]
    require(len(matches)==1,"UI_DUMP_TERMINAL")
    doc=raw[:-len(matches[0])]
    require(doc.startswith(DUMP_PREFIX+b"<hierarchy ") and doc.endswith(b"</hierarchy>") and
            doc.count(b"<hierarchy")==1 and doc.count(b"</hierarchy>")==1 and
            b"<!" not in doc and b"<?" not in doc[len(DUMP_PREFIX):],"UI_DUMP_ENVELOPE")
    try:root=ET.fromstring(doc)
    except (ValueError,ET.ParseError):raise Hold("UI_XML") from None
    require(root.tag=="hierarchy" and root.get("rotation")=="0" and
            0<len(list(root.iter("node")))<=MAX_NODES and
            all(n.tag in ("hierarchy","node") for n in root.iter()),"UI_TREE")
    return root

def path_of(node, parents):
    seq = []
    while node in parents:
        parent = parents[node]
        seq.append(list(parent).index(node))
        node = parent
    return tuple(reversed(seq))

def owned(node, parents, content):
    box = strict_bounds(node)
    if node.get("package") != PKG or box is None or not encloses(strict_bounds(content), box):
        return False
    p = node
    child_box=box
    while p is not content:
        parent=parents.get(p)
        if parent is None or parent.get("package")!=PKG:
            return False
        parent_box=strict_bounds(parent)
        if not encloses(parent_box,child_box):
            return False
        p=parent
        child_box=parent_box
    return True

def exact(node, label):
    # Exact label or description only; a contradictory second string does
    # not qualify. Other source shapes remain diagnostic-only UNKNOWN.
    t, d = node.get("text", ""), node.get("content-desc", "")
    return (t == label and d in ("", label)) or (d == label and t in ("", label))

def unique_label(nodes, parents, content, label):
    require(label in LABELS or label in SYNTHETIC_VALUES, "UI_LABEL_NOT_PINNED")
    matches = [n for n in nodes if n.get("text","")==label or n.get("content-desc","")==label]
    require(len(matches) == 1 and exact(matches[0],label) and owned(matches[0], parents, content), "UI_LABEL_UNIQUE_OWNER")
    return matches[0]

ORDINALS=("COOKING","RECIPES","SETTINGS")
NAV_LABELS=("在煮","食谱","设置")
CHILD_FLAGS=CANONICAL_FLAGS+("checked","password")
CLASS_KINDS={"android.view.View":"VIEW","android.widget.TextView":"TEXT_VIEW",
    "android.widget.ImageView":"IMAGE_VIEW","android.widget.Button":"BUTTON",
    "android.widget.CheckBox":"CHECK_BOX","android.widget.RadioButton":"RADIO_BUTTON",
    "android.widget.CompoundButton":"COMPOUND_BUTTON","android.widget.Switch":"SWITCH",
    "android.widget.EditText":"EDIT_TEXT","android.widget.FrameLayout":"FRAME_LAYOUT"}
CAP_CHILDREN=8

def inert(n):
    return n.get("enabled")=="true" and n.get("selected")=="false" and all(n.get(k)=="false" for k in ACTION_FLAGS)

def blank(n):
    return all(n.get(k)=="" for k in ("text","content-desc","resource-id"))

def count_kind(n):
    return ("ZERO","ONE","TWO","THREE")[n] if 0<=n<=3 else "FOUR_TO_EIGHT" if n<=CAP_CHILDREN else "OVER_CAP"

def bool_kind(v):
    return "TRUE" if v=="true" else "FALSE" if v=="false" else "MISSING" if v is None else "INVALID"

def string_kind(v,expected):
    return "MISSING" if v is None else "BLANK" if v=="" else "EXACT_EXPECTED" if v==expected else "OTHER"

def resource_kind(v):
    return "MISSING" if v is None else "BLANK" if v=="" else "NONEMPTY"

def geo_kind(parent,child):
    if parent is None or child is None:return "INVALID"
    if parent==child:return "EXACT_PARENT"
    return "STRICT_INSIDE" if encloses(parent,child) else "OUTSIDE"

def peer_overlap(node,children):
    b=strict_bounds(node)
    others=[strict_bounds(x) for x in children if x is not node]
    if b is None or any(x is None for x in others):return "UNKNOWN"
    return "OVERLAP" if any(max(b[0],x[0])<min(b[2],x[2]) and max(b[1],x[1])<min(b[3],x[3]) for x in others) else "NONE"

def role_like(n,item,parents,content):
    return (parents.get(n) is item and n.get("class")=="android.view.View" and not tuple(n)
            and blank(n) and inert(n) and n.get("checked")=="false" and n.get("password")=="false"
            and owned(n,parents,content) and strict_bounds(n) is not None and strict_bounds(n)==strict_bounds(item))

def old_child_predicate(label,item,expected,parents,content):
    # Literal V8 child gate remains strict; diagnostic verdict only.
    children=tuple(item)
    return (len(children) in (1,2) and children.count(label)==1 and not tuple(label)
            and label.get("class")=="android.widget.TextView" and label.get("text")==expected
            and label.get("content-desc")=="" and label.get("resource-id")=="" and inert(label)
            and owned(label,parents,content))

def inspect(root):
    require(root.tag=="hierarchy" and root.get("rotation")=="0","NAV_ROOT")
    nodes=list(root.iter("node"))
    require(0<len(nodes)<=MAX_NODES and all(n.tag in ("hierarchy","node") for n in root.iter()),"NAV_TREE")
    parents={child:parent for parent in root.iter() for child in parent}
    roots=[n for n in nodes if n.get("package")==PKG and n.get("resource-id")=="android:id/content"
           and n.get("class")=="android.widget.FrameLayout" and strict_bounds(n) is not None]
    require(len(roots)==1,"NAV_CONTENT_ROOT");content=roots[0]
    labels=tuple(unique_label(nodes,parents,content,label) for label in NAV_LABELS)
    items=tuple(parents.get(n) for n in labels)
    require(None not in items and len(set(items))==3,"NAV_DISTINCT_ITEMS")
    group=parents.get(items[0])
    require(group is not None and group is not content and all(parents.get(n) is group for n in items)
            and tuple(group)==items,"NAV_GROUP")
    require(group.get("class")=="android.view.View" and blank(group) and inert(group)
            and owned(group,parents,content),"NAV_GROUP_OWNER")
    gb,cb=strict_bounds(group),strict_bounds(content)
    require(gb[0]==cb[0] and gb[2]==cb[2] and gb[1]>(cb[1]+cb[3])//2,"NAV_BOTTOM")
    heading=unique_label(nodes,parents,content,"在煮的东西")
    empty=unique_label(nodes,parents,content,"先建一份食谱，再开火")
    require(heading not in tuple(group.iter()) and empty not in tuple(group.iter())
            and all(strict_bounds(n)[3]<=gb[1] for n in (heading,empty)),"NAV_ROUTE")
    chain=[];current=group
    while True:
        chain.append(current)
        require(len(chain)<=5 and inert(current) and owned(current,parents,content),"NAV_ANCESTOR")
        if current is content:
            require(current.get("class")=="android.widget.FrameLayout" and current.get("resource-id")=="android:id/content"
                    and current.get("text")=="" and current.get("content-desc")=="","NAV_CONTENT")
            break
        require(current.get("class") in ("android.view.View","androidx.compose.ui.platform.ComposeView",
                 "androidx.compose.ui.platform.AndroidComposeView") and blank(current),"NAV_ANCESTOR")
        current=parents[current]
    boxes=[]
    for idx,(label,item) in enumerate(zip(labels,items)):
        # Require the exact known required label, but observe other direct
        # siblings without making them an authorized locator or action.
        require(not tuple(label) and label.get("class")=="android.widget.TextView"
                and label.get("text")==NAV_LABELS[idx] and label.get("content-desc")==""
                and label.get("resource-id")=="" and inert(label) and owned(label,parents,content),"NAV_LABEL")
        require(item.get("class")=="android.view.View" and blank(item) and owned(item,parents,content)
                and item.get("enabled")=="true" and item.get("selected")==("true" if idx==0 else "false")
                and item.get("clickable")==("false" if idx==0 else "true")
                and item.get("focusable") in ("true","false")
                and all(item.get(k)=="false" for k in ("long-clickable","scrollable","focused","checkable")),"NAV_ITEM")
        b=strict_bounds(item)
        require(b[1]==gb[1] and b[3]==gb[3] and encloses(b,strict_bounds(label)),"NAV_ITEM_GEOMETRY")
        boxes.append(b)
    require(boxes[0][0]==gb[0] and boxes[2][2]==gb[2]
            and boxes[0][2]==boxes[1][0] and boxes[1][2]==boxes[2][0],"NAV_ITEM_NONOVERLAP")
    # Fixed output structure. No exact raw text, package, coords, ID, path,
    # class string or unbounded child count is returned.
    rows=[];eligible=True
    for idx,(label,item) in enumerate(zip(labels,items)):
        ordinal=ORDINALS[idx];expected=NAV_LABELS[idx];children=tuple(item)
        rows.append((ordinal+"_COUNT",count_kind(len(children))))
        prior=old_child_predicate(label,item,expected,parents,content)
        rows.append((ordinal+"_V8_LABEL_GATE","PASS" if prior else "HOLD"))
        extras=tuple(n for n in children if n is not label)
        prior_extra=prior and (not extras or (len(extras)==1 and role_like(extras[0],item,parents,content)))
        rows.append((ordinal+"_V8_ROLE_GATE","PASS" if prior_extra else "HOLD"))
        if len(children)>CAP_CHILDREN:
            return tuple(rows),False
        for slot in range(CAP_CHILDREN):
            key=ordinal+"_SLOT_"+str(slot+1)
            if slot>=len(children):rows.append((key,"ABSENT"));continue
            n=children[slot];box=strict_bounds(n)
            owner="OWN" if owned(n,parents,content) else "FOREIGN" if n.get("package") not in (None,"",PKG) else "UNCONFIRMED"
            attrs=tuple(bool_kind(n.get(k)) for k in CHILD_FLAGS)
            geo=geo_kind(strict_bounds(item),box)
            value=("REQUIRED_LABEL" if n is label else "OTHER_CHILD",
                   CLASS_KINDS.get(n.get("class"),"MISSING" if not n.get("class") else "OTHER"),
                   string_kind(n.get("text"),expected),string_kind(n.get("content-desc"),expected),
                   resource_kind(n.get("resource-id")),owner,
                   "LEAF" if not tuple(n) else "NESTED_ONE" if len(tuple(n))==1 else "NESTED_MULTIPLE",
                   geo,peer_overlap(n,children),"ROLE_LIKE" if role_like(n,item,parents,content) else "NOT_ROLE_LIKE",*attrs)
            rows.append((key,";".join(value)))
            if owner!="OWN" or geo in ("INVALID","OUTSIDE") or any(v in ("MISSING","INVALID") for v in attrs):eligible=False
            # Nested descendants are opaque to the fixed direct-child
            # classification, but still must be exact owned, geometrically
            # contained and canonically flagged throughout the ancestry.
            for descendant in n.iter("node"):
                if descendant is n:continue
                if not owned(descendant,parents,content) or any(descendant.get(k) not in ("true","false") for k in CHILD_FLAGS):
                    eligible=False
    # Original V8 global Boolean envelope remains mandatory for an
    # accepted diagnostic; malformed outside direct scope does not pass.
    if not all(all(n.get(flag) in ("true","false") for flag in CANONICAL_FLAGS) for n in nodes):eligible=False
    return tuple(rows),eligible
