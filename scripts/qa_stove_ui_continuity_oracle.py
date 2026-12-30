"""Pure source-only locator oracle for the isolated StoveSide old UI qualification.

No device/network/file IO, coordinate execution, tokens, app data, or persistence.
Actual hierarchy may differ from these source-derived narrow candidate shapes.
No match/unknown/flattened/duplicate/foreign overlap is HOLD, never fallback.
The returned private witness is not an authorization; exact owned app window,
UID/offline/installed bytes/no-choice flags and a fresh second observation
must separately guard a future action. Never log any witness values.
"""
from dataclasses import dataclass
import re
import xml.etree.ElementTree as ET

PKG = "cn.levanll.stoveside"
MAX_UI = 256 * 1024
MAX_NODES = 1500
ACTION_FLAGS = ("clickable", "focusable", "long-clickable", "checkable", "scrollable", "focused")
CANONICAL_FLAGS = ("enabled", "selected") + ACTION_FLAGS
# Closed, source-pinned labels. No arbitrary selectors or fuzzy search.
LABELS = frozenset((
    "设置", "Settings", "食谱", "Recipes", "在煮", "Cooking",
    "Language", "语言", "English", "Timer alarm", "到点提醒",
    "Vibrate only", "仅震动", "Sound + vibrate", "响铃 + 震动",
    "New recipe", "新建食谱", "No recipes yet — paste one to start",
    "Notes (optional)", "Paste & auto-split", "Paste the recipe text",
    "Preview", "Use 2 steps", "Save", "Cook", "Note for this run",
    "e.g. heat was high, cut 2 min next time", "Cancel", "On the stove",
    "在煮的东西", "先建一份食谱，再开火", "Create a recipe, then start cooking",
    "Current 1.0.7", "Current 1.0.10", "Parsed result is editable",
    "1. DOTQATimed  ·  120s  DOTQATimedNote", "2. DOTQAUntimed  ·  0s  ",
    "What to do", "Minutes (blank = none)", "Note", "Dish name", "1", "2", "Back", "Add step", "Step 1", "Step 2",
    "Delete", "Cook: DOTQARecipe", "Delete recipe: DOTQARecipe", "View steps", "View steps: DOTQARecipe",
    "Start", "Done", "Pause", "Overdue", "+1 min", "Read full step 1", "Read full step 2",
))
SYNTHETIC_VALUES = frozenset((
    "", "DOTQARecipe", "DOTQATemplateNote", "DOTQATimed", "DOTQATimedNote",
    "DOTQAUntimed", "DOTQAPostNote",
    "DOTQARecipe\n",
    "DOTQARecipe\n1. DOTQATimed 2 min DOTQATimedNote",
    "DOTQARecipe\n1. DOTQATimed 2 min DOTQATimedNote\n",
    "DOTQARecipe\n1. DOTQATimed 2 min DOTQATimedNote\n2. DOTQAUntimed",
    "DOTQARecipe #1", "0/2 steps done", "2m", "Tap to note this run",
    *("DOTQATimedNote"[:i] for i in range(len("DOTQATimedNote")+1)),
))
class Hold(Exception): pass

def require(ok, label):
    if not ok:
        raise Hold(label)

@dataclass(frozen=True)
class Witness:
    path: tuple
    bounds: tuple
    identity: tuple
    # Fixed action class only. Never emit path, text or bounds.
    kind: str

def strict_bounds(node):
    raw = node.get("bounds", "")
    match = re.fullmatch(r"\[([0-9]{1,4}),([0-9]{1,4})\]\[([0-9]{1,4}),([0-9]{1,4})\]", raw)
    if match is None:
        return None
    box = tuple(map(int, match.groups()))
    x1, y1, x2, y2 = box
    return box if 0 <= x1 < x2 <= 4096 and 0 <= y1 < y2 <= 4096 else None

def contains(box, point):
    return box is not None and box[0] <= point[0] < box[2] and box[1] <= point[1] < box[3]

def encloses(outer, inner):
    return outer is not None and inner is not None and outer[0] <= inner[0] < inner[2] <= outer[2] and outer[1] <= inner[1] < inner[3] <= outer[3]

# Android14 DumpCommand + AccessibilityNodeInfoDumper and platform
# KXmlSerializer startDocument("UTF-8", true): one XML document followed
# immediately by the fixed stdout terminal println. The tty can frame its
# one terminal line as LF or CRLF. No actual raw earlier receipt inferred.
DUMP_PREFIX=b"<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>"
DUMP_SUFFIX=(b"UI hierchary dumped to: /dev/tty\n",b"UI hierchary dumped to: /dev/tty\r\n")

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

def parse_xml(raw):
    require(type(raw) is bytes and 0 < len(raw) <= MAX_UI, "UI_BOUND")
    require(b"<!DOCTYPE" not in raw.upper() and b"<!ENTITY" not in raw.upper(), "UI_XML_DECL")
    # A future device lane must independently validate its exact dump
    # envelope and extract a single XML document before calling this oracle.
    try:
        root = ET.fromstring(raw)
    except (ValueError, ET.ParseError):
        raise Hold("UI_XML") from None
    require(root.tag == "hierarchy" and root.get("rotation") == "0", "UI_ROOT")
    nodes = list(root.iter("node"))
    require(0 < len(nodes) <= MAX_NODES and all(n.tag in ("hierarchy", "node") for n in root.iter()), "UI_TREE")
    # The actual Android hierarchy provides these Boolean properties.
    # Unknown/missing/malformed action flags are not evidence of inertness.
    require(all(all(n.get(flag) in ("true","false") for flag in CANONICAL_FLAGS) for n in nodes),"UI_FLAGS")
    parents = {child: parent for parent in root.iter() for child in parent}
    roots = [n for n in nodes if n.get("package") == PKG and n.get("resource-id") == "android:id/content"
             and n.get("class") == "android.widget.FrameLayout" and strict_bounds(n) is not None]
    require(len(roots) == 1, "UI_CONTENT_ROOT")
    return root, nodes, parents, roots[0]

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

def hit_unambiguous(node, nodes, parents, content):
    box = strict_bounds(node)
    require(box is not None and owned(node,parents,content), "UI_BOUNDS")
    center = ((box[0]+box[2])//2, (box[1]+box[3])//2)
    ancestors=set()
    p=node
    while p in parents:
        p=parents[p]
        ancestors.add(p)
        if p is content:break
    for candidate in nodes:
        if candidate is node:
            continue
        require(all(candidate.get(k) in ("true","false") for k in CANONICAL_FLAGS),"UI_FLAGS")
        actionable=any(candidate.get(k)=="true" for k in ACTION_FLAGS)
        foreign=candidate.get("package")!=PKG
        if actionable or foreign:
            b=strict_bounds(candidate)
            require(b is not None,"UI_COMPETING_UNKNOWN_BOUNDS")
            if not contains(b,center):continue
            # Source app uses LazyColumn/scroll containers. Only a proven
            # same-content, own, ancestor with full enclosing geometry and
            # solely a scroll action may structurally contain the target.
            # This does not assert physical touch routing. A sibling scroll,
            # checkable/focusable/long-clickable/clickable/focused ancestor,
            # foreign/unknown geometry or flag always remains HOLD.
            scroll_only=(candidate in ancestors and not foreign and
                         candidate.get("enabled")=="true" and
                         candidate.get("class") in ("android.view.View","android.widget.ScrollView") and
                         candidate.get("scrollable")=="true" and
                         all(candidate.get(k)=="false" for k in ACTION_FLAGS if k!="scrollable") and
                         owned(candidate,parents,content) and encloses(b,box))
            require(scroll_only,"UI_COMPETING_HIT")
    return box

# Diagnostic-only initial old UI controls. The caller's stage/label pair
# is literal and no raw label, package, class, text, geometry or count is
# emitted. Categories describe an already-read candidate; never grant
# authority or cause another read, retry, fallback or input.
INITIAL_DIRECT_DIAGNOSTICS={
    "OLD_SETTINGS":"设置",
    "OLD_ENGLISH":"English",
    "OLD_VIBRATE":"Vibrate only",
}
DIRECT_CLASS_KINDS={
    "android.view.View":"VIEW",
    "android.widget.Button":"BUTTON",
    "android.widget.TextView":"TEXT_VIEW",
    "android.widget.CheckBox":"CHECK_BOX",
    "android.widget.RadioButton":"RADIO_BUTTON",
    "android.widget.CompoundButton":"COMPOUND_BUTTON",
    "android.widget.Switch":"SWITCH",
    "android.widget.EditText":"EDIT_TEXT",
}

def direct_diag(stage,key,value):
    print("STOVE_DIRECT_UI_INITIAL_"+stage+"_"+key+"="+value,flush=True)

# V5 only: source old AppRoot bottom NavigationBar contains exactly three
# ordered selectable items (Cooking, Recipes, Settings); null icon
# descriptions and Text labels. Compose's Tab semantics exposes selected
# and unselected clickability, but not a distinctive XML class/role.
# Accept only this explicit finite sibling shape, never a generic parent
# search or fallback. Actual unsupported/flattened hierarchy is HOLD.
# V7 bounded diagnosis over the same already-parsed hierarchy only.
# Actual text, class names, resource identifiers, coordinates, exact
# numeric counts, and the private witness are never emitted.
def nav_child_diagnostics(idx,label,item,nodes,parents,content):
    ordinal=("COOKING","RECIPES","SETTINGS")[idx]
    expected=("在煮","食谱","设置")[idx]
    def emit(key,val):
        direct_diag("OLD_SETTINGS","NAV_"+ordinal+"_"+key,val)
    def count(values):
        return "ZERO" if len(values)==0 else "ONE" if len(values)==1 else "MULTIPLE"
    def blank_kind(value):
        return "MISSING" if value is None else "BLANK" if value=="" else "DUPLICATE_EXPECTED" if value==expected else "OTHER_NONEMPTY"
    def class_kind(n):
        v=n.get("class")
        return DIRECT_CLASS_KINDS.get(v,"MISSING" if v is None or v=="" else "OTHER")
    def resource_kind(n):
        v=n.get("resource-id")
        return "MISSING" if v is None else "BLANK" if v=="" else "NONEMPTY"
    def truth(value):
        return "TRUE" if value else "FALSE"
    emit("RAW_MENTIONS",count([n for n in nodes if n.get("text","")==expected or n.get("content-desc","")==expected]))
    emit("ITEM_CHILD_COUNT",count(tuple(item)))
    emit("ITEM_SOLE_EXACT_LABEL",truth(tuple(item)==(label,)))
    emit("LABEL_CHILD_COUNT",count(tuple(label)))
    emit("LABEL_CLASS",class_kind(label))
    emit("LABEL_TEXT","EXACT" if label.get("text")==expected else blank_kind(label.get("text")))
    emit("LABEL_DESCRIPTION",blank_kind(label.get("content-desc")))
    emit("LABEL_RESOURCE",resource_kind(label))
    emit("LABEL_OWNER",truth(owned(label,parents,content)))
    emit("LABEL_INERT",truth(label.get("enabled")=="true" and label.get("selected")=="false" and
         all(label.get(k)=="false" for k in ACTION_FLAGS)))
    emit("ITEM_CLASS",class_kind(item))
    emit("ITEM_TEXT",blank_kind(item.get("text")))
    emit("ITEM_DESCRIPTION",blank_kind(item.get("content-desc")))
    emit("ITEM_RESOURCE",resource_kind(item))
    emit("ITEM_OWNER",truth(owned(item,parents,content)))
    for n,prefix in ((label,"LABEL"),(item,"ITEM")):
        for flag,key in (("enabled","ENABLED"),("selected","SELECTED"),("clickable","CLICKABLE"),
                         ("focusable","FOCUSABLE"),("focused","FOCUSED"),("checkable","CHECKABLE"),
                         ("long-clickable","LONG_CLICKABLE"),("scrollable","SCROLLABLE")):
            # Original parse requires canonical Boolean flags.
            emit(prefix+"_"+key,truth(n.get(flag)=="true"))
        emit(prefix+"_BOUNDS","VALID" if strict_bounds(n) is not None else "INVALID")
    emit("LABEL_IN_ITEM",truth(encloses(strict_bounds(item),strict_bounds(label))))

def old_initial_settings_nav_candidate(raw):
    root,nodes,parents,content=parse_xml(raw)
    labels=tuple(unique_label(nodes,parents,content,label) for label in ("在煮","食谱","设置"))
    items=tuple(parents.get(n) for n in labels)
    require(None not in items and len(set(items))==3,"UI_NAV_DISTINCT_DIRECT_ITEMS")
    direct_diag("OLD_SETTINGS","NAV_DISTINCT_DIRECT_ITEMS","PASS")
    group=parents.get(items[0])
    require(group is not None and group is not content and
            all(parents.get(n) is group for n in items) and tuple(group)==items,"UI_NAV_EXACT_SIBLING_GROUP")
    direct_diag("OLD_SETTINGS","NAV_EXACT_SIBLING_GROUP","PASS")
    def inert(n):
        return (n.get("enabled")=="true" and n.get("selected")=="false" and
                all(n.get(flag)=="false" for flag in ACTION_FLAGS))
    def blank(n):
        return n.get("text")=="" and n.get("content-desc")=="" and n.get("resource-id")==""
    require(group.get("class")=="android.view.View" and blank(group) and inert(group)
            and owned(group,parents,content),"UI_NAV_GROUP_OWNER")
    direct_diag("OLD_SETTINGS","NAV_GROUP_OWNER","PASS")
    gb=strict_bounds(group);cb=strict_bounds(content)
    require(gb[0]==cb[0] and gb[2]==cb[2] and gb[1]>(cb[1]+cb[3])//2,"UI_NAV_BOTTOM_GROUP")
    direct_diag("OLD_SETTINGS","NAV_BOTTOM_GROUP","PASS")
    # The known empty Cooking route content must be above this bottom row,
    # not nested inside it or re-used as a generic shared parent.
    heading=unique_label(nodes,parents,content,"在煮的东西")
    empty=unique_label(nodes,parents,content,"先建一份食谱，再开火")
    require(heading not in tuple(group.iter()) and empty not in tuple(group.iter()) and
            all(strict_bounds(n)[3]<=gb[1] for n in (heading,empty)),"UI_NAV_OLD_ROUTE")
    direct_diag("OLD_SETTINGS","NAV_OLD_ROUTE","PASS")
    boxes=[]
    role_siblings=[]
    for idx,(label,item) in enumerate(zip(labels,items)):
        nav_child_diagnostics(idx,label,item,nodes,parents,content)
        ordinal=("COOKING","RECIPES","SETTINGS")[idx]
        children=tuple(item)
        require(len(children) in (1,2) and children.count(label)==1 and
                not tuple(label) and label.get("class")=="android.widget.TextView"
                and label.get("text")==("在煮","食谱","设置")[idx] and label.get("content-desc")==""
                and label.get("resource-id")=="" and inert(label) and owned(label,parents,content),
                "UI_NAV_EXACT_LABEL_CHILD")
        direct_diag("OLD_SETTINGS","NAV_"+ordinal+"_LABEL_PREDICATE","PASS")
        # AndroidX SemanticsNode.emitFakeNodes adds one role-only fake
        # child for a merging Role.Tab with a real label; no parent
        # content description is declared by this source. The virtual
        # child uses the parent's geometry and default View class.
        # XML does not expose positive role identity. Only admit this
        # exact inert source-compatible finite shape; never treat it as
        # a separate target or infer the prior actual sibling.
        extra=tuple(n for n in children if n is not label)
        if extra:
            role=extra[0]
            def role_diag(key,value):
                direct_diag("OLD_SETTINGS","NAV_"+ordinal+"_ROLE_CHILD_"+key,value)
            role_diag("CLASS","VIEW" if role.get("class")=="android.view.View" else "OTHER" if role.get("class") else "MISSING")
            role_diag("BLANK","PASS" if blank(role) else "HOLD")
            role_diag("LEAF","PASS" if not tuple(role) else "HOLD")
            role_diag("OWNER","PASS" if owned(role,parents,content) else "HOLD")
            role_diag("INERT","PASS" if inert(role) and role.get("checked")=="false" and role.get("password")=="false" else "HOLD")
            role_diag("EXACT_ITEM_BOUNDS","PASS" if strict_bounds(role) is not None and strict_bounds(role)==strict_bounds(item) else "HOLD")
            require(len(extra)==1 and parents.get(role) is item and role.get("class")=="android.view.View"
                    and not tuple(role) and blank(role) and inert(role)
                    and role.get("checked")=="false" and role.get("password")=="false"
                    and owned(role,parents,content) and strict_bounds(role) is not None
                    and strict_bounds(role)==strict_bounds(item),"UI_NAV_ROLE_CHILD")
            role_siblings.append(role)
            role_diag("SOURCE_COMPATIBLE","PASS")
        else:
            direct_diag("OLD_SETTINGS","NAV_"+ordinal+"_ROLE_CHILD","NONE")
        require(item.get("class")=="android.view.View" and blank(item) and owned(item,parents,content)
                and item.get("enabled")=="true" and item.get("selected")==("true" if idx==0 else "false")
                and item.get("clickable")==("false" if idx==0 else "true")
                and all(item.get(k)=="false" for k in ("long-clickable","scrollable","focused","checkable")),
                "UI_NAV_EXACT_ITEM_FLAGS")
        direct_diag("OLD_SETTINGS","NAV_"+ordinal+"_ITEM_PREDICATE","PASS")
        b=strict_bounds(item)
        require(b[1]==gb[1] and b[3]==gb[3] and encloses(b,strict_bounds(label)),"UI_NAV_ITEM_GEOMETRY")
        direct_diag("OLD_SETTINGS","NAV_"+ordinal+"_ITEM_GEOMETRY","PASS")
        boxes.append(b)
    require(boxes[0][0]==gb[0] and boxes[2][2]==gb[2] and
            boxes[0][2]==boxes[1][0] and boxes[1][2]==boxes[2][0],"UI_NAV_ITEM_NONOVERLAP")
    direct_diag("OLD_SETTINGS","NAV_ITEM_NONOVERLAP","PASS")
    target=items[2]
    box=hit_unambiguous(target,nodes,parents,content)
    direct_diag("OLD_SETTINGS","NAV_HIT_GEOMETRY","PASS")
    # AppRoot's Scaffold bottomBar is not the screen's LazyColumn or
    # nested scroll container. This exact action never inherits the
    # generic scroll-only hit exception used by other source controls.
    chain=[]
    current=group
    while True:
        chain.append(current)
        require(len(chain)<=5 and inert(current) and owned(current,parents,content),
                "UI_NAV_ANCESTOR_INERT")
        if current is content:
            require(current.get("class")=="android.widget.FrameLayout" and
                    current.get("resource-id")=="android:id/content" and
                    current.get("text")=="" and current.get("content-desc")=="","UI_NAV_CONTENT_ANCHOR")
            break
        require(current.get("class") in ("android.view.View","androidx.compose.ui.platform.ComposeView",
                                         "androidx.compose.ui.platform.AndroidComposeView") and blank(current),
                "UI_NAV_ANCESTOR_SHAPE")
        current=parents[current]
    direct_diag("OLD_SETTINGS","NAV_ANCESTOR_CHAIN","PASS")
    # Bind exact group, all three item/label attributes, enclosing ancestor
    # path and route markers across the existing three private witnesses.
    # Never print the witness.
    identity=tuple((path_of(n,parents),tuple(sorted(n.attrib.items())))
                   for n in (*chain,*items,*labels,*role_siblings,heading,empty))
    direct_diag("OLD_SETTINGS","NAV_EXACT_SOURCE_SHAPE","PASS")
    return Witness(path_of(target,parents),box,identity,"DIRECT_CLICK")

def candidate_click(raw, label, diagnostic_stage=None):
    if diagnostic_stage is not None:
        require(diagnostic_stage in INITIAL_DIRECT_DIAGNOSTICS and
                INITIAL_DIRECT_DIAGNOSTICS[diagnostic_stage]==label,"UI_DIRECT_DIAGNOSTIC_STAGE")
    root, nodes, parents, content = parse_xml(raw)
    if diagnostic_stage is not None:
        mentions=[n for n in nodes if n.get("text","")==label or n.get("content-desc","")==label]
        direct_diag(diagnostic_stage,"RAW_MENTIONS","ZERO" if not mentions else "ONE" if len(mentions)==1 else "MULTIPLE")
        if len(mentions)==1:
            direct_diag(diagnostic_stage,"LABEL_CHANNEL","EXACT" if exact(mentions[0],label) else "CONTRADICTORY")
            direct_diag(diagnostic_stage,"LABEL_OWNER","EXACT_OWNED" if owned(mentions[0],parents,content) else "UNADMITTED")
    node = unique_label(nodes, parents, content, label)
    if diagnostic_stage is not None:
        kind=DIRECT_CLASS_KINDS.get(node.get("class"),"MISSING" if not node.get("class") else "OTHER")
        direct_diag(diagnostic_stage,"CLASS",kind)
        for flag,key in (("enabled","ENABLED"),("clickable","CLICKABLE"),("long-clickable","LONG_CLICKABLE"),
                         ("scrollable","SCROLLABLE"),("focusable","FOCUSABLE"),("focused","FOCUSED"),
                         ("checkable","CHECKABLE"),("selected","SELECTED")):
            # parse_xml already requires canonical booleans.
            direct_diag(diagnostic_stage,key,"TRUE" if node.get(flag)=="true" else "FALSE")
        direct_diag(diagnostic_stage,"DIRECT_PREDICATE","PASS" if
            node.get("enabled")=="true" and node.get("clickable")=="true"
            and node.get("class") in ("android.view.View","android.widget.Button")
            and node.get("long-clickable")=="false" and node.get("scrollable")=="false" else "HOLD")
    # Exact V3 admission predicate preserved, independent of diagnostics.
    require(node.get("enabled") == "true" and node.get("clickable") == "true"
            and node.get("class") in ("android.view.View", "android.widget.Button")
            and node.get("long-clickable") == "false" and node.get("scrollable")=="false", "UI_DIRECT_ACTION")
    box = hit_unambiguous(node, nodes, parents, content)
    if diagnostic_stage is not None:
        direct_diag(diagnostic_stage,"HIT_GEOMETRY","PASS")
    return Witness(path_of(node, parents), box, tuple(sorted(node.attrib.items())), "DIRECT_CLICK")

def visible_label(raw, label):
    _, nodes, parents, content = parse_xml(raw)
    node = unique_label(nodes, parents, content, label)
    return Witness(path_of(node, parents), strict_bounds(node), tuple(sorted(node.attrib.items())), "VISIBLE_LABEL")

def node_branch_identity(node,parents):
    return (path_of(node,parents),node.get("class"),node.get("package"),node.get("resource-id"))

def direct_container(node,parents,content,scroll=False):
    return node is not None and node is not content and owned(node,parents,content) and (
        node.get("enabled")=="true" and node.get("class") in
        (("android.view.View","android.widget.ScrollView") if scroll else ("android.view.View",)) and
        node.get("scrollable")==("true" if scroll else "false") and
        all(node.get(k)=="false" for k in ACTION_FLAGS if k!="scrollable"))

def edit_branch(nodes,parents,content,label):
    marker=unique_label(nodes,parents,content,label)
    scope=parents.get(marker)
    require(direct_container(scope,parents,content),"UI_EDITOR_FIELD_SCOPE")
    fields=[n for n in scope if n.get("class")=="android.widget.EditText"]
    require(len(fields)==1,"UI_EDITOR_FIELD_UNIQUE")
    field=fields[0]
    require(list(scope)==[marker,field] and owned(field,parents,content),"UI_EDITOR_FIELD_BRANCH")
    return scope,field

def paste_sheet(raw,expected,ready):
    require(expected in SYNTHETIC_VALUES and type(ready) is bool,"UI_PASTE_VALUE")
    root,nodes,parents,content=parse_xml(raw)
    fields=[n for n in nodes if n.get("class")=="android.widget.EditText"]
    require(len(fields)==1,"UI_PASTE_FIELD_UNIQUE")
    field=fields[0]
    require(owned(field,parents,content) and field.get("text")==expected and
            field.get("enabled")=="true" and field.get("focusable")=="true","UI_PASTE_FIELD_VALUE")
    preview=unique_label(nodes,parents,content,"Preview")
    actions=parents.get(preview)
    require(direct_container(actions,parents,content) and preview.get("clickable")=="true","UI_PASTE_ACTION_ROW")
    sheet=parents.get(actions)
    require(direct_container(sheet,parents,content),"UI_PASTE_SHEET")
    # Old PasteSheet source: direct title, OutlinedTextField, action Row,
    # then (only after preview) one hint and two-row LazyColumn. Spacers
    # have no accessible semantics. Admit only that finite structure; no
    # broad common-ancestor search or generic field/Preview pairing.
    title_matches=[n for n in nodes if n.get("class")!="android.widget.EditText" and
                   (n.get("text")=="Paste the recipe text" or n.get("content-desc")=="Paste the recipe text")]
    title=[n for n in title_matches if parents.get(n) is sheet]
    require(len(title)==1 and exact(title[0],"Paste the recipe text") and owned(title[0],parents,content),"UI_PASTE_TITLE")
    title=title[0]
    if parents.get(field) is sheet:
        field_branch=field
        require(title_matches==[title],"UI_PASTE_TITLE_DUPLICATE")
    else:
        field_branch=parents.get(field)
        require(direct_container(field_branch,parents,content) and parents.get(field_branch) is sheet,"UI_PASTE_FIELD_BRANCH")
        extras=[n for n in field_branch if n is not field]
        require(len(extras)<=1 and all(exact(n,"Paste the recipe text") and owned(n,parents,content) for n in extras),
                "UI_PASTE_FIELD_BRANCH")
        require(set(title_matches)=={title,*extras},"UI_PASTE_TITLE_DUPLICATE")
    require(owned(preview,parents,content),"UI_PASTE_PREVIEW_OWNER")
    if not ready:
        require(list(actions)==[preview] and list(sheet)==[title,field_branch,actions],"UI_PASTE_SHEET_BRANCH")
        use=None
    else:
        use=unique_label(nodes,parents,content,"Use 2 steps")
        hint=unique_label(nodes,parents,content,"Parsed result is editable")
        first=unique_label(nodes,parents,content,"1. DOTQATimed  ·  120s  DOTQATimedNote")
        second=unique_label(nodes,parents,content,"2. DOTQAUntimed  ·  0s  ")
        rows=parents.get(first)
        require(rows is parents.get(second) and direct_container(rows,parents,content,scroll=True) and list(rows)==[first,second],
                "UI_PASTE_PREVIEW_ROWS")
        require(list(actions)==[preview,use] and parents.get(use) is actions and
                list(sheet)==[title,field_branch,actions,hint,rows] and
                all(owned(n,parents,content) for n in (use,hint,first,second)) and
                use.get("enabled")=="true" and use.get("clickable")=="true","UI_PASTE_READY_BRANCH")
    token=(node_branch_identity(sheet,parents),node_branch_identity(title,parents),
           node_branch_identity(field_branch,parents),node_branch_identity(field,parents),
           node_branch_identity(actions,parents),node_branch_identity(preview,parents))
    return root,nodes,parents,content,field,preview,use,token

def editor_scaffold(raw):
    root,nodes,parents,content=parse_xml(raw)
    title=unique_label(nodes,parents,content,"New recipe")
    back=unique_label(nodes,parents,content,"Back")
    save=unique_label(nodes,parents,content,"Save")
    topbar=parents.get(title)
    require(topbar is parents.get(back) and topbar is parents.get(save) and
            direct_container(topbar,parents,content) and list(topbar)==[back,title,save] and
            back.get("clickable")=="true" and save.get("clickable")=="true","UI_EDITOR_TOPBAR")
    dish_scope,dish=edit_branch(nodes,parents,content,"Dish name")
    note_scope,note=edit_branch(nodes,parents,content,"Notes (optional)")
    lazy=parents.get(dish_scope)
    require(lazy is parents.get(note_scope) and direct_container(lazy,parents,content,scroll=True),"UI_EDITOR_LIST")
    paste=unique_label(nodes,parents,content,"Paste & auto-split")
    add=unique_label(nodes,parents,content,"Add step")
    actions=parents.get(paste)
    require(actions is parents.get(add) and parents.get(actions) is lazy and direct_container(actions,parents,content)
            and list(actions)==[paste,add] and paste.get("clickable")=="true" and add.get("clickable")=="true","UI_EDITOR_ACTION_ROW")
    children=list(lazy)
    require(children[:3]==[dish_scope,note_scope,actions] and len(children)<=5,"UI_EDITOR_LIST_BRANCH")
    # Remaining visible rows can only be the source fixture's first/second
    # StepEditorCard in order, never unrelated app content. Actual clipped
    # rows may not be exposed; the previously exact preview is independent.
    for i,row in enumerate(children[3:],1):
        require(direct_container(row,parents,content),"UI_EDITOR_STEP_CARD")
        headings=[n for n in row.iter("node") if raw_label(n,"Step "+str(i))]
        require(len(headings)==1 and exact(headings[0],"Step "+str(i)) and owned(headings[0],parents,content),"UI_EDITOR_STEP_CARD")
    scaffold=parents.get(topbar)
    require(scaffold is parents.get(lazy) and direct_container(scaffold,parents,content) and
            list(scaffold)==[topbar,lazy],"UI_EDITOR_SCAFFOLD")
    token=tuple(node_branch_identity(n,parents) for n in (scaffold,topbar,title,back,save,lazy,dish_scope,dish,note_scope,note,actions,paste,add))
    return root,nodes,parents,content,dish,note,paste,save,token

def field_candidate(raw, label, expected, focused):
    require(type(focused) is bool and expected in SYNTHETIC_VALUES, "UI_VALUE_NOT_PINNED")
    if label=="Paste the recipe text":
        root,nodes,parents,content,field,_,_,token=paste_sheet(raw,expected,False)
    else:
        require(label in ("Dish name","Notes (optional)"),"UI_EDITOR_FIELD_LABEL")
        root,nodes,parents,content,dish,note,_,_,token=editor_scaffold(raw)
        field=dish if label=="Dish name" else note
    require(field.get("enabled")=="true" and field.get("focusable")=="true" and field.get("text")==expected,"UI_FIELD_OWNER_VALUE")
    focused_nodes=[n for n in nodes if n.get("focused")=="true"]
    if focused:
        require(focused_nodes==[field],"UI_FOCUSED_UNIQUE")
        box=strict_bounds(field)
    else:
        require(len(focused_nodes)<=1 and all(owned(n,parents,content) for n in focused_nodes),"UI_FOCUSED_OTHER")
        box=hit_unambiguous(field,nodes,parents,content)
    return Witness(path_of(field,parents),box,tuple(sorted(field.attrib.items()))+(("scope_token",token),),
                   "FOCUSED_FIELD" if focused else "FIELD_CLICK")

def paste_preview_candidate(raw, expected, token):
    field=field_candidate(raw,"Paste the recipe text",expected,True)
    require(field_token(field)==token,"UI_FIELD_IDENTITY_DRIFT")
    _,nodes,parents,content,_,preview,_,scope=paste_sheet(raw,expected,False)
    require(preview.get("enabled")=="true" and preview.get("clickable")=="true","UI_PASTE_PREVIEW_ACTION")
    box=hit_unambiguous(preview,nodes,parents,content)
    return Witness(path_of(preview,parents),box,tuple(sorted(preview.attrib.items()))+(("scope_token",scope),),"DIRECT_CLICK")

def paste_use_candidate(raw, expected, token):
    _,nodes,parents,content,_,_,use,scope=paste_sheet(raw,expected,True)
    require(scope==token[-1],"UI_PASTE_SCOPE_DRIFT")
    box=hit_unambiguous(use,nodes,parents,content)
    return Witness(path_of(use,parents),box,tuple(sorted(use.attrib.items()))+(("scope_token",scope),),"DIRECT_CLICK")

def editor_paste_candidate(raw):
    _,nodes,parents,content,dish,note,paste,_,token=editor_scaffold(raw)
    require(dish.get("text")==note.get("text")=="" and paste.get("enabled")=="true","UI_EDITOR_INITIAL")
    box=hit_unambiguous(paste,nodes,parents,content)
    return Witness(path_of(paste,parents),box,tuple(sorted(paste.attrib.items()))+(("scope_token",token),),"DIRECT_CLICK")

def editor_save_candidate(raw,note_value,token):
    field=field_candidate(raw,"Notes (optional)",note_value,True)
    require(field_token(field)==token,"UI_FIELD_IDENTITY_DRIFT")
    _,nodes,parents,content,dish,_,_,save,scope=editor_scaffold(raw)
    require(scope==token[-1] and dish.get("text")=="DOTQARecipe" and save.get("enabled")=="true","UI_EDITOR_SAVE_SCOPE")
    box=hit_unambiguous(save,nodes,parents,content)
    return Witness(path_of(save,parents),box,tuple(sorted(save.attrib.items()))+(("scope_token",scope),),"DIRECT_CLICK")

def focused_field(raw, label, expected):
    return field_candidate(raw,label,expected,True)

def selected_label(raw,label):
    _,nodes,parents,content=parse_xml(raw)
    node=unique_label(nodes,parents,content,label)
    require(node.get("selected")=="true" and node.get("enabled")=="true","UI_SELECTION")
    return Witness(path_of(node,parents),strict_bounds(node),tuple(sorted(node.attrib.items())),"SELECTED")

def note_row_candidate(raw):
    _,nodes,parents,content=parse_xml(raw)
    title=unique_label(nodes,parents,content,"DOTQATimed")
    note=unique_label(nodes,parents,content,"DOTQATimedNote")
    parent=parents.get(title)
    require(parent is not None and parent is parents.get(note) and list(parent)==[title,note] and
            owned(parent,parents,content) and parent.get("class")=="android.view.View" and
            parent.get("clickable")=="true" and parent.get("enabled")=="true" and
            encloses(strict_bounds(parent),strict_bounds(title)) and encloses(strict_bounds(parent),strict_bounds(note)),
            "UI_NOTE_ROW")
    box=hit_unambiguous(parent,nodes,parents,content)
    return Witness(path_of(parent,parents),box,tuple(sorted(parent.attrib.items())),"NOTE_ROW")

def common_scope(raw, labels):
    _,nodes,parents,content=parse_xml(raw)
    found=[unique_label(nodes,parents,content,label) for label in labels]
    require(len(set(found))==len(found),"UI_SCOPE_DISTINCT")
    def chain(n):
        out=[n]
        while out[-1] in parents:out.append(parents[out[-1]])
        return out
    chains=[chain(n) for n in found]
    common=set(chains[0]).intersection(*[set(c) for c in chains[1:]])
    scope=next((n for n in chains[0] if n in common),None)
    require(scope is not None and scope is not content and scope not in found and
            owned(scope,parents,content) and scope.get("class")=="android.view.View" and
            all(encloses(strict_bounds(scope),strict_bounds(n)) for n in found),"UI_COMMON_SCOPE")
    return Witness(path_of(scope,parents),strict_bounds(scope),tuple(sorted(scope.attrib.items())),"SCOPED_LABELS")

def structural(node, parents, content):
    return node is not None and owned(node,parents,content) and node.get("class")=="android.view.View" and (
        node.get("enabled")=="true" and all(node.get(k)=="false" for k in ACTION_FLAGS))

def scope_witness(node,parents,kind):
    return Witness(path_of(node,parents),strict_bounds(node),tuple(sorted(node.attrib.items())),kind)

def template_scope(raw, old):
    require(type(old) is bool,"UI_TEMPLATE_MODE")
    _,nodes,parents,content=parse_xml(raw)
    title=unique_label(nodes,parents,content,"DOTQARecipe")
    note=unique_label(nodes,parents,content,"DOTQATemplateNote")
    col=parents.get(title)
    require(col is parents.get(note) and structural(col,parents,content),"UI_TEMPLATE_COLUMN")
    row=parents.get(col)
    require(row is not content and structural(row,parents,content),"UI_TEMPLATE_ROW")
    cook=unique_label(nodes,parents,content,"Cook" if old else "Cook: DOTQARecipe")
    delete=unique_label(nodes,parents,content,"Delete" if old else "Delete recipe: DOTQARecipe")
    if old:
        require(list(col)==[title,note],"UI_TEMPLATE_COLUMN_ORDER")
    else:
        # Source current View steps button intentionally has separate exact
        # text and accessibility description; never use it as an action.
        step_controls=[n for n in nodes if n.get("text")=="View steps" or n.get("content-desc")=="View steps: DOTQARecipe"]
        require(len(step_controls)==1,"UI_TEMPLATE_STEPS_UNIQUE")
        step=step_controls[0]
        require(owned(step,parents,content) and (step.get("text",""),step.get("content-desc",""))==("View steps","View steps: DOTQARecipe")
                and list(col)==[title,step,note],"UI_TEMPLATE_COLUMN_ORDER")
    require(list(row)==[col,cook,delete] and all(owned(n,parents,content) for n in (cook,delete)) and
            all(n.get("enabled")=="true" and n.get("clickable")=="true" for n in (cook,delete)),
            "UI_TEMPLATE_CARD_BRANCH")
    return (scope_witness(row,parents,"TEMPLATE_ROW"),scope_witness(col,parents,"TEMPLATE_COLUMN"),
            scope_witness(title,parents,"TEMPLATE_TITLE"),scope_witness(note,parents,"TEMPLATE_NOTE"))

def cook_recipe_candidate(raw):
    card=template_scope(raw,True)
    button=candidate_click(raw,"Cook")
    return Witness(button.path,button.bounds,button.identity+(("template_scope",card),),"DIRECT_CLICK")

def raw_label(node,label):
    return node.get("text","")==label or node.get("content-desc","")==label

def node_at(root,path):
    n=root
    for i in path:n=list(n)[i]
    return n

def pending_scope(raw, post=False, old=False):
    require(type(post) is bool and type(old) is bool,"UI_PENDING_MODE")
    timed_note="DOTQAPostNote" if post else "DOTQATimedNote"
    root,nodes,parents,content=parse_xml(raw)
    title=unique_label(nodes,parents,content,"DOTQARecipe #1")
    progress=unique_label(nodes,parents,content,"0/2 steps done")
    header_col=parents.get(title)
    require(header_col is parents.get(progress) and structural(header_col,parents,content)
            and list(header_col)==[title,progress],"UI_COOK_HEADER_COLUMN")
    header=parents.get(header_col)
    require(structural(header,parents,content),"UI_COOK_HEADER")
    delete=unique_label(nodes,parents,content,"Delete")
    require(list(header)==[header_col,delete] and delete.get("enabled")=="true" and delete.get("clickable")=="true",
            "UI_COOK_HEADER_BRANCH")
    card=parents.get(header)
    require(card is not content and structural(card,parents,content),"UI_COOK_CARD")
    tw=common_scope(raw,("1","DOTQATimed",timed_note,"2m"))
    uw=common_scope(raw,("2","DOTQAUntimed","Tap to note this run"))
    timed=node_at(root,tw.path);untimed=node_at(root,uw.path)
    require(timed is not untimed and structural(timed,parents,content) and structural(untimed,parents,content)
            and parents.get(timed) is card and parents.get(untimed) is card and
            tw.bounds[3]<=uw.bounds[1],"UI_PENDING_ROW_SCOPE")
    # Current source has one collapsed reader button following each row;
    # legacy source has none. No generic common list ancestor or cross-card
    # binding. Divider is non-semantic in the admitted hierarchy; any other
    # exposed branch is unknown and HOLD, not a guessed exemption.
    if old:
        require(list(card)==[header,timed,untimed],"UI_COOK_CARD_BRANCH")
    else:
        reader1=unique_label(nodes,parents,content,"Read full step 1")
        reader2=unique_label(nodes,parents,content,"Read full step 2")
        require(list(card)==[header,timed,reader1,untimed,reader2],"UI_COOK_CARD_BRANCH")
    def row_controls(row):
        own=list(row.iter("node"))
        result=[]
        for label in ("Start","Done"):
            matches=[n for n in own if raw_label(n,label)]
            require(len(matches)==1 and exact(matches[0],label) and owned(matches[0],parents,content)
                    and parents.get(matches[0]) is row and matches[0].get("enabled")=="true"
                    and matches[0].get("clickable")=="true","UI_NONRUNNING_CONTROLS")
            result.append(scope_witness(matches[0],parents,"READ_ONLY_CONTROL"))
        require(not any(raw_label(n,label) for n in own for label in ("Pause","Overdue","+1 min")),"UI_RUNNING_MARKER")
        return tuple(result)
    control1=row_controls(timed);control2=row_controls(untimed)
    for label in ("Start","Done"):
        require(sum(raw_label(n,label) for n in nodes)==2,"UI_NONRUNNING_GLOBAL")
    allowed={"","2","DOTQAUntimed","Tap to note this run","Start","Done"}
    require(all(n.get("text","") in allowed and n.get("content-desc","") in allowed for n in untimed.iter("node")),
            "UI_UNTIMED_VISIBLE_VALUE")
    # Sampled UI shows non-running Start controls and no visible timer on
    # the second row. Neither pending DB status nor exact stored duration
    # is inferred. No Start/Done effect.
    return (scope_witness(card,parents,"COOK_CARD"),scope_witness(header,parents,"COOK_HEADER"),
            tw,uw,control1,control2)

def field_token(witness):
    require(type(witness) is Witness and witness.kind=="FOCUSED_FIELD","UI_FIELD_KIND")
    attrs=dict(witness.identity)
    return (witness.path,witness.bounds,attrs.get("class"),attrs.get("package"),attrs.get("resource-id"),attrs.get("scope_token"))

def stable(first, second):
    require(type(first) is Witness and type(second) is Witness and first == second, "UI_WITNESS_DRIFT")
    return second

def source_self_test():
    from xml.sax.saxutils import quoteattr
    def node(text="",desc="",cls="android.view.View",box="[0,0][100,100]",package=PKG,
             click="false",focusable="false",focused="false",res="",children="",enabled="true",
             longclick="false",checkable="false",scrollable="false",selected="false"):
        attrs = dict(text=text, **{"content-desc":desc}, **{"class":cls}, bounds=box, package=package,
                     clickable=click, focusable=focusable, focused=focused, **{"resource-id":res},
                     enabled=enabled, **{"long-clickable":longclick},checkable=checkable,scrollable=scrollable,selected=selected)
        return "<node "+" ".join(k+"="+quoteattr(v) for k,v in attrs.items())+">"+children+"</node>"
    def document(body,foreign=""):
        c=node(cls="android.widget.FrameLayout",box="[0,0][1080,1920]",res="android:id/content",children=body)
        return ("<hierarchy rotation=\"0\">"+c+foreign+"</hierarchy>").encode()
    button=node(text="English",cls="android.widget.Button",box="[100,200][300,300]",click="true",focusable="true")
    raw=document(button)
    witness=candidate_click(raw,"English")
    assert witness.kind=="DIRECT_CLICK" and stable(witness,candidate_click(raw,"English"))==witness
    assert visible_label(raw,"English").kind=="VISIBLE_LABEL"
    def reject(fn,*args):
        try:fn(*args)
        except Hold:return
        raise AssertionError("unsafe candidate admitted")
    # Diagnostic path cannot change V3 result or leak any raw hierarchy.
    import contextlib,io
    for stage,label in INITIAL_DIRECT_DIAGNOSTICS.items():
        for kw,reason in (({},None),({"cls":"android.widget.TextView"},"UI_DIRECT_ACTION"),
                ({"cls":"sensitive.raw.class"},"UI_DIRECT_ACTION"),({"enabled":"false"},"UI_DIRECT_ACTION"),
                ({"click":"false"},"UI_DIRECT_ACTION"),({"longclick":"true"},"UI_DIRECT_ACTION"),
                ({"scrollable":"true"},"UI_DIRECT_ACTION")):
            options=dict(text=label,box="[100,200][300,300]",click="true",cls="android.widget.Button",res="SENSITIVE_RAW_ID")
            options.update(kw)
            sample=document(node(**options))
            with contextlib.redirect_stdout(io.StringIO()) as output:
                try:result=candidate_click(sample,label,stage)
                except Hold as exc:assert str(exc)==reason
                else:assert reason is None and result==candidate_click(sample,label)
            receipt=output.getvalue()
            assert "SENSITIVE" not in receipt and "sensitive.raw.class" not in receipt and "[100" not in receipt and label not in receipt
            assert "RAW_MENTIONS=ONE" in receipt and "LABEL_CHANNEL=EXACT" in receipt and "LABEL_OWNER=EXACT_OWNED" in receipt
            assert ("DIRECT_PREDICATE=PASS" in receipt)==(reason is None)
            assert ("HIT_GEOMETRY=PASS" in receipt)==(reason is None)
        for body,kind in (("","ZERO"),(node(text=label)+node(text=label),"MULTIPLE")):
            with contextlib.redirect_stdout(io.StringIO()) as output:
                reject(candidate_click,document(body or node(text="unrelated")),label,stage)
            assert "RAW_MENTIONS="+kind in output.getvalue()
            assert "DIRECT_PREDICATE=" not in output.getvalue()
        reject(candidate_click,raw,label,"UNKNOWN_STAGE")

    # Exact first old settings source NavBar candidate. This is a finite
    # synthetic possibility, not actual APK hierarchy evidence.
    navtitle=node(text="在煮的东西",cls="android.widget.TextView",box="[20,40][400,100]")
    navempty=node(text="先建一份食谱，再开火",cls="android.widget.TextView",box="[20,300][600,400]")
    navlabels=tuple(node(text=txt,cls="android.widget.TextView",box=f"[{idx*360+100},1780][{idx*360+260},1870]")
                    for idx,txt in enumerate(("在煮","食谱","设置")))
    navitems=tuple(node(box=f"[{idx*360},1700][{(idx+1)*360},1920]",children=navlabels[idx],
                        click="false" if idx==0 else "true",focusable="true",selected="true" if idx==0 else "false")
                   for idx in range(3))
    group=node(box="[0,1700][1080,1920]",children="".join(navitems))
    def navdoc(g=group,extra="",f=""):
        return document(navtitle+navempty+g+extra,f)
    with contextlib.redirect_stdout(io.StringIO()) as output:
        nav=old_initial_settings_nav_candidate(navdoc())
        assert nav.kind=="DIRECT_CLICK" and nav.bounds==(720,1700,1080,1920)
        assert nav==old_initial_settings_nav_candidate(navdoc())
        assert "STOVE_DIRECT_UI_INITIAL_OLD_SETTINGS_NAV_EXACT_SOURCE_SHAPE=PASS" in output.getvalue()
        assert "设置" not in output.getvalue() and "1780" not in output.getvalue()
        drift=old_initial_settings_nav_candidate(navdoc(group.replace('focusable="true"','focusable="false"',1)))
        assert nav!=drift
    with contextlib.redirect_stdout(io.StringIO()):
        assert old_initial_settings_nav_candidate(navdoc(node(box="[0,1600][1080,1920]",children=group))).kind=="DIRECT_CLICK"
        assert old_initial_settings_nav_candidate(navdoc(node(box="[0,0][1080,1920]",children=group,
                        cls="androidx.compose.ui.platform.ComposeView"))).kind=="DIRECT_CLICK"
    for bad in (
        navdoc(node(box="[0,1600][1080,1920]",children=group,scrollable="true")),
        navdoc(node(box="[0,1600][1080,1920]",children=group,enabled="false")),
        navdoc(node(box="[0,1600][1080,1920]",children=group,selected="true")),
        navdoc(node(box="[0,1600][1080,1920]",children=group,cls="android.widget.ScrollView")),
        navdoc(node(box="[0,1600][1080,1920]",children=group,res="other")),
        navdoc(node(box="[0,1600][1080,1920]",children=group,text="other")),
        navdoc(node(box="[0,1600][1080,1920]",children=group,cls="foreign.unknown")),
        navdoc(node(box="[0,1600][1080,1920]",children=group,focusable="true")),
        navdoc().replace(b'scrollable="false"',b'scrollable="true"',1),
        navdoc(group.replace(navitems[2],navlabels[2])), # flattened label
        navdoc(group.replace(navitems[2],node(box="[720,1700][1080,1920]",children=navitems[2]))),
        navdoc(group.replace(navitems[2],navitems[2].replace('clickable="true"','clickable="false"',1))),
        navdoc(group.replace(navitems[0],navitems[0].replace('selected="true"','selected="false"',1))),
        navdoc(group.replace(navitems[2],navitems[2].replace('selected="false"','selected="true"',1))),
        navdoc(group.replace(navitems[2],navitems[2].replace('checkable="false"','checkable="true"',1))),
        navdoc(group.replace(navitems[2],navitems[2].replace('focused="false"','focused="true"',1))),
        navdoc(group.replace(navitems[2],navitems[2].replace('scrollable="false"','scrollable="true"',1))),
        navdoc(group.replace(navlabels[2],navlabels[2].replace('content-desc=""','content-desc="Other"',1))),
        navdoc(group.replace(navlabels[2],navlabels[2].replace('content-desc="" ','',1))),
        navdoc(group.replace(navitems[2],navitems[2].replace('resource-id="" ','',1))),
        navdoc(group.replace(navitems[2],navitems[2]+node(box="[0,1700][1,1920]"))),
        navdoc(group.replace(navitems[2],navitems[2].replace("[720,1700]","[700,1700]",1))),
        navdoc(group.replace(navitems[2],navitems[2].replace("[720,1700]","[740,1700]",1))),
        navdoc(group.replace(navlabels[2],navlabels[2]+node(box="[740,1750][1000,1880]",click="true"))),
        navdoc(extra=node(text="设置")),
        navdoc(extra=node(box="[790,1750][1000,1880]",click="true")),
        navdoc(extra=node(box="[790,1750][1000,1880]",focusable="true")),
        navdoc(extra=node(box="invalid",scrollable="true")),
        navdoc(f=node(box="[790,1750][1000,1880]",package="foreign.pkg")),
        navdoc(group.replace(navitems[2],navitems[2].replace('package="'+PKG+'"','package="foreign.pkg"',1))),
        navdoc(node(box="[0,1600][1080,1920]",children=group,
                    click="true")), # competing enclosing action
        navdoc(group.replace(navitems[0]+navitems[1],navitems[1]+navitems[0])),
        document(navtitle+navempty+navitems[0]+navitems[1]+navitems[2]),
    ):
        with contextlib.redirect_stdout(io.StringIO()):
            reject(old_initial_settings_nav_candidate,bad)
    # Source-only exact first failing child diagnostics; original label
    # gate still HOLD, and no later ordinal or raw sentinel is emitted.
    for idx,ordinal in enumerate(("COOKING","RECIPES","SETTINGS")):
        lbl=navlabels[idx];item=navitems[idx]
        for changed,key,value in (
            (lbl.replace('class="android.widget.TextView"','class="sensitive.raw.class"'),"LABEL_CLASS","OTHER"),
            (lbl.replace('resource-id=""','resource-id="SENSITIVE_RAW_RESOURCE"'),"LABEL_RESOURCE","NONEMPTY"),
            (lbl.replace('content-desc=""','content-desc="'+("在煮","食谱","设置")[idx]+'"'),"LABEL_DESCRIPTION","DUPLICATE_EXPECTED"),
            (lbl.replace('content-desc="" ','',1),"LABEL_DESCRIPTION","MISSING"),
            (lbl.replace('focusable="false"','focusable="true"'),"LABEL_FOCUSABLE","TRUE"),
            (lbl.replace('></node>','>'+node(box=f"[{idx*360+110},1790][{idx*360+120},1800]")+'</node>'),"LABEL_CHILD_COUNT","ONE"),
            (lbl+node(box=f"[{idx*360+110},1790][{idx*360+120},1800]"),"ITEM_CHILD_COUNT","MULTIPLE"),
        ):
            sample=navdoc(group.replace(item,item.replace(lbl,changed)))
            with contextlib.redirect_stdout(io.StringIO()) as captured:
                try:old_initial_settings_nav_candidate(sample)
                except Hold as exc:assert str(exc)==("UI_NAV_ROLE_CHILD" if key=="ITEM_CHILD_COUNT" else "UI_NAV_EXACT_LABEL_CHILD")
                else:raise AssertionError("diagnostic changed original label gate")
            receipt=captured.getvalue()
            prefix="STOVE_DIRECT_UI_INITIAL_OLD_SETTINGS_NAV_"+ordinal+"_"
            assert prefix+key+"="+value in receipt
            assert (prefix+"LABEL_PREDICATE=PASS" in receipt)==(key=="ITEM_CHILD_COUNT")
            assert "SENSITIVE_RAW" not in receipt and "sensitive.raw" not in receipt and "[17" not in receipt and "设置" not in receipt
            for later in ("COOKING","RECIPES","SETTINGS")[idx+1:]:
                assert "_NAV_"+later+"_" not in receipt

    # V8 source-compatible role-like sibling: exactly one direct blank,
    # inert own View leaf with the same item bounds. Both direct orderings
    # are allowed since AndroidX accessibility orders children by bounds.
    # All accepted optional sibling attributes and paths enter the witness.
    def role_node(idx,**kw):
        args=dict(box=f"[{idx*360},1700][{(idx+1)*360},1920]")
        args.update(kw)
        return node(**args).replace('></node>',' checked="false" password="false"></node>',1)
    roles=tuple(role_node(idx) for idx in range(3))
    after=group
    before=group
    for idx in range(3):
        after=after.replace(navitems[idx],navitems[idx].replace(navlabels[idx],navlabels[idx]+roles[idx]))
        before=before.replace(navitems[idx],navitems[idx].replace(navlabels[idx],roles[idx]+navlabels[idx]))
    with contextlib.redirect_stdout(io.StringIO()) as captured:
        one=old_initial_settings_nav_candidate(navdoc(after))
        two=old_initial_settings_nav_candidate(navdoc(before))
        assert one.kind==two.kind=="DIRECT_CLICK" and one.bounds==two.bounds==nav.bounds
        assert one!=two and one!=nav and one==old_initial_settings_nav_candidate(navdoc(after))
        for ordinal in ("COOKING","RECIPES","SETTINGS"):
            assert "_NAV_"+ordinal+"_ROLE_CHILD_SOURCE_COMPATIBLE=PASS" in captured.getvalue()
    for idx in range(3):
        # IDs/description/flags/class/owner/geometry or nested nodes
        # cannot substitute for the source-compatible role-only leaf.
        role=roles[idx]
        invalid=(
            role_node(idx,cls="android.widget.ImageView"),
            role_node(idx,cls="unknown.View"),
            role_node(idx,text="UNKNOWN_ROLE_TEXT"),
            role_node(idx,desc="UNKNOWN_ROLE_DESC"),
            role_node(idx,res="UNKNOWN_ROLE_ID"),
            role_node(idx,package="other.pkg"),
            role_node(idx,box=f"[{idx*360+10},1700][{(idx+1)*360},1920]"),
            role_node(idx,box=f"[{idx*360},1700][{(idx+1)*360},1919]"),
            role_node(idx,box="bad"),
            role_node(idx,click="true"),
            role_node(idx,focusable="true"),
            role_node(idx,focused="true"),
            role_node(idx,longclick="true"),
            role_node(idx,scrollable="true"),
            role_node(idx,checkable="true"),
            role_node(idx,selected="true"),
            role_node(idx,enabled="false"),
            role.replace('checked="false"','checked="true"'),
            role.replace('checked="false" ',''),
            role.replace('password="false"','password="true"'),
            role.replace('password="false"',''),
            role.replace('content-desc="" ',''),
            role.replace('bounds="','bounds="x',1),
            role+role,
            role.replace('</node>',node(box=f"[{idx*360+10},1750][{idx*360+20},1760]")+'</node>'),
        )
        for bad_role in invalid:
            with contextlib.redirect_stdout(io.StringIO()) as captured:
                reject(old_initial_settings_nav_candidate,navdoc(after.replace(role,bad_role,1)))
            receipt=captured.getvalue()
            assert "UNKNOWN_ROLE" not in receipt and "other.pkg" not in receipt and "[17" not in receipt
    reject(candidate_click,document(button+button),"English")
    reject(candidate_click,document(button+node(text="English",desc="Settings",box="[800,900][900,1000]")),"English")
    for suffix in DUMP_SUFFIX:
        assert dump_envelope(DUMP_PREFIX+raw+suffix).tag=="hierarchy"
    correct=DUMP_PREFIX+raw+DUMP_SUFFIX[0]
    for bad in (b"garbage"+correct,correct+b"garbage",raw+DUMP_SUFFIX[0],DUMP_PREFIX+raw,
                DUMP_PREFIX+raw+b"\n"+DUMP_SUFFIX[0],DUMP_PREFIX+raw+raw+DUMP_SUFFIX[0],
                DUMP_PREFIX+b"<!--extra-->"+raw+DUMP_SUFFIX[0],
                DUMP_PREFIX+raw+b"<!--extra-->"+DUMP_SUFFIX[0],
                correct.replace(b"/dev/tty",b"/tmp/out")):
        reject(dump_envelope,bad)
    reject(candidate_click,document(node(text="English",click="false")),"English")
    reject(candidate_click,document(node(text="English",desc="Settings",click="true")),"English")
    reject(candidate_click,document(button, node(text="foreign",package="foreign.pkg",box="[150,200][300,300]",click="true")),"English")
    reject(candidate_click,document(button+node(box="[150,200][300,300]",click="true")),"English")
    reject(candidate_click,document(button+node(box="unknown",click="true")),"English")
    for flag in ("checkable","scrollable","focusable","longclick","focused"):
        reject(candidate_click,document(button+node(box="[150,200][300,300]",**{flag:"true"})),"English")
        reject(candidate_click,document(button+node(box="[150,200][300,300]",**{flag:"UNKNOWN"})),"English")
        reject(candidate_click,document(button+node(box="unknown",**{flag:"true"})),"English")
    reject(candidate_click,document(button+node(box="[150,200][300,300]").replace('focusable="false"',"")),"English")
    # Known own scroll-only ancestor may contain a direct child target.
    scroll=node(box="[50,100][400,400]",scrollable="true",children=button)
    assert candidate_click(document(scroll),"English").kind=="DIRECT_CLICK"
    for flag in ("checkable","focusable","longclick","focused","click"):
        reject(candidate_click,document(node(box="[50,100][400,400]",scrollable="true",children=button,**{flag:"true"})),"English")
    reject(candidate_click,document(node(box="[50,100][150,250]",children=button)),"English")
    reject(candidate_click,document(node(box="[50,100][400,400]",children=node(box="[50,100][150,250]",children=button))),"English")
    reject(candidate_click,document(node(box="unknown",children=button)),"English")
    reject(candidate_click,document(node(box="[50,100][150,250]",scrollable="true",children=button)),"English")
    reject(candidate_click,document(button),"arbitrary")
    reject(candidate_click,raw.replace(b'rotation="0"',b'rotation="1"'),"English")
    reject(parse_xml,b'<!DOCTYPE x [<!ENTITY z "a">]>'+raw)
    reject(stable,witness,candidate_click(document(button.replace("[100,200][300,300]","[100,210][300,310]")),"English"))
    marker=node(text="Paste the recipe text",box="[100,100][600,160]")
    field=node(text="DOTQARecipe",cls="android.widget.EditText",box="[100,160][600,420]",focusable="true",focused="true")
    preview=node(text="Preview",box="[100,430][300,480]",click="true",focusable="true")
    actionrow=node(box="[90,425][610,490]",children=preview)
    scope=node(box="[70,70][700,900]",children=marker+field+actionrow)
    edit=document(scope)
    a=focused_field(edit,"Paste the recipe text","DOTQARecipe")
    assert a.kind=="FOCUSED_FIELD" and stable(a,focused_field(edit,"Paste the recipe text","DOTQARecipe"))==a
    reject(focused_field,edit,"Paste the recipe text","DOTQATemplateNote")
    reject(focused_field,document(marker+field),"Paste the recipe text","DOTQARecipe")
    # Prior V2 generic common ancestor accepted unrelated title/field/
    # Preview branches. Exact direct source sheet rejects the shape.
    broad=node(box="[70,70][700,900]",children=
        node(box="[90,90][610,170]",children=marker)+
        node(box="[90,150][610,425]",children=field)+actionrow)
    reject(focused_field,document(broad),"Paste the recipe text","DOTQARecipe")
    broad2=node(box="[70,70][700,900]",children=marker+
        node(box="[90,150][610,425]",children=field)+node(box="[80,420][630,500]",children=actionrow))
    reject(focused_field,document(broad2),"Paste the recipe text","DOTQARecipe")
    # Same source field/action identity through exact Preview and Use;
    # the fixture text is synthetic, not an actual UI claim.
    final_value="DOTQARecipe\n1. DOTQATimed 2 min DOTQATimedNote\n2. DOTQAUntimed"
    final_field=node(text=final_value,cls="android.widget.EditText",box="[100,160][600,420]",focusable="true",focused="true")
    pre=document(node(box="[70,70][700,900]",children=marker+final_field+actionrow))
    token=field_token(focused_field(pre,"Paste the recipe text",final_value))
    assert paste_preview_candidate(pre,final_value,token).kind=="DIRECT_CLICK"
    use=node(text="Use 2 steps",box="[330,430][570,480]",click="true",focusable="true")
    ready_actions=node(box="[90,425][610,490]",children=preview+use)
    hint=node(text="Parsed result is editable",box="[100,510][600,560]")
    first=node(text="1. DOTQATimed  ·  120s  DOTQATimedNote",box="[100,580][600,640]")
    second=node(text="2. DOTQAUntimed  ·  0s  ",box="[100,650][600,710]")
    rows=node(box="[90,570][610,720]",scrollable="true",children=first+second)
    ready=document(node(box="[70,70][700,900]",children=marker+final_field+ready_actions+hint+rows))
    assert paste_use_candidate(ready,final_value,token).kind=="DIRECT_CLICK"
    # Prior V2 global Use button could be under another panel.
    split_use=document(node(box="[70,70][700,900]",children=marker+final_field+actionrow+hint+rows)+
        node(box="[90,425][610,490]",children=use))
    reject(paste_use_candidate,split_use,final_value,token)
    reject(paste_use_candidate,ready.replace(first.encode(),b""),final_value,token)
    changed=token[:-1]+(("other-scope",),)
    reject(paste_use_candidate,ready,final_value,changed)
    reject(paste_preview_candidate,pre,final_value,changed)
    # Old source editor Scaffold: exact direct topbar and LazyColumn with
    # distinct title/note field branches and their own action row.
    back=node(desc="Back",box="[10,10][70,90]",click="true",focusable="true")
    edtitle=node(text="New recipe",box="[80,10][700,90]")
    save=node(text="Save",box="[800,10][1000,90]",click="true",focusable="true")
    topbar=node(box="[0,0][1080,100]",children=back+edtitle+save)
    dish_label=node(text="Dish name",box="[30,110][500,150]")
    dish=node(text="DOTQARecipe",cls="android.widget.EditText",box="[30,160][1000,220]",focusable="true")
    dish_scope=node(box="[20,105][1060,230]",children=dish_label+dish)
    note_label=node(text="Notes (optional)",box="[30,250][500,290]")
    note=node(text="DOTQATemplateNote",cls="android.widget.EditText",box="[30,300][1000,420]",focusable="true",focused="true")
    note_scope=node(box="[20,240][1060,430]",children=note_label+note)
    paste=node(text="Paste & auto-split",box="[30,450][500,510]",click="true",focusable="true")
    add=node(text="Add step",box="[520,450][1000,510]",click="true",focusable="true")
    editor_actions=node(box="[20,440][1060,520]",children=paste+add)
    lazy=node(box="[0,100][1080,1900]",scrollable="true",children=dish_scope+note_scope+editor_actions)
    editor=document(node(box="[0,0][1080,1920]",children=topbar+lazy))
    ntoken=field_token(focused_field(editor,"Notes (optional)","DOTQATemplateNote"))
    assert editor_save_candidate(editor,"DOTQATemplateNote",ntoken).kind=="DIRECT_CLICK"
    empty_editor=editor.replace(b'text="DOTQARecipe"',b'text=""').replace(b'text="DOTQATemplateNote"',b'text=""')
    assert editor_paste_candidate(empty_editor).kind=="DIRECT_CLICK"
    # Prior V2 save_click accepted title A/Notes B/unrelated Save C.
    split_save=document(node(box="[0,0][1080,1920]",children=
        node(box="[0,0][1080,100]",children=back+edtitle)+lazy+node(box="[800,10][1000,90]",children=save)))
    reject(editor_save_candidate,split_save,"DOTQATemplateNote",ntoken)
    split_editor=document(node(box="[0,0][1080,1920]",children=topbar+
        node(box="[0,100][1080,1900]",scrollable="true",children=dish_scope+editor_actions)+note_scope))
    reject(editor_save_candidate,split_editor,"DOTQATemplateNote",ntoken)
    reject(editor_save_candidate,editor,"DOTQATemplateNote",ntoken[:-1]+(("other-editor",),))
    reject(focused_field,document(scope+field),"Paste the recipe text","DOTQARecipe")
    for competitor in (node(cls="android.view.View",focused="true",box="[800,800][900,900]"),
                       node(cls="android.view.View",focused="true",package="foreign.pkg",box="[800,800][900,900]"),
                       node(cls="android.widget.EditText",focused="unknown",box="[800,800][900,900]")):
        reject(focused_field,document(scope+competitor),"Paste the recipe text","DOTQARecipe")
    reject(focused_field,document(scope.replace('focused="true"','focused="false"')),"Paste the recipe text","DOTQARecipe")
    reject(focused_field,document(scope),"Paste the recipe text","real user data")
    recipe=node(text="DOTQARecipe",box="[10,10][250,60]")
    template=node(text="DOTQATemplateNote",box="[10,80][250,120]")
    col=node(box="[0,0][260,130]",children=recipe+template)
    cook=node(desc="Cook",box="[300,20][400,90]",click="true",focusable="true",cls="android.widget.Button")
    delete=node(desc="Delete",box="[410,20][490,90]",click="true",focusable="true",cls="android.widget.Button")
    card=node(box="[0,0][500,130]",children=col+cook+delete)
    assert cook_recipe_candidate(document(card)).kind=="DIRECT_CLICK"
    assert template_scope(document(card),True)
    reject(cook_recipe_candidate,document(recipe+template+cook+delete))
    reject(cook_recipe_candidate,document(node(box="[0,0][500,130]",children=col)+
                    node(box="[0,0][500,130]",children=cook+delete)))
    reject(template_scope,document(node(box="[0,0][500,160]",children=recipe+node(box="[0,70][260,130]",children=template))+cook+delete),True)
    step=node(text="View steps",desc="View steps: DOTQARecipe",box="[10,60][250,80]",click="true",focusable="true")
    newcol=node(box="[0,0][260,130]",children=recipe+step+template)
    newcook=cook.replace('desc="Cook"','desc="Cook: DOTQARecipe"').replace('content-desc="Cook"','content-desc="Cook: DOTQARecipe"')
    newdelete=delete.replace('content-desc="Delete"','content-desc="Delete recipe: DOTQARecipe"')
    newcard=node(box="[0,0][500,130]",children=newcol+newcook+newdelete)
    assert template_scope(document(newcard),False)
    reject(template_scope,document(node(box="[0,0][500,130]",children=newcol)+node(box="[0,0][500,130]",children=newcook+newdelete)),False)
    # Canonical source structural cook card, header and two distinct rows;
    # current card also has the two collapsed reader buttons.
    ctitle=node(text="DOTQARecipe #1",box="[30,25][400,60]")
    progress=node(text="0/2 steps done",box="[30,70][400,100]")
    hcol=node(box="[20,20][500,110]",children=ctitle+progress)
    hdelete=node(desc="Delete",box="[600,20][750,100]",click="true",focusable="true")
    header=node(box="[10,10][790,120]",children=hcol+hdelete)
    ttitle=node(text="DOTQATimed",box="[90,150][300,185]")
    tnote=node(text="DOTQATimedNote",box="[90,190][300,230]")
    tcol=node(box="[80,140][360,250]",click="true",focusable="true",children=ttitle+tnote)
    timer=node(text="2m",box="[400,160][480,200]")
    tstart=node(desc="Start",box="[500,150][580,230]",click="true",focusable="true")
    tdone=node(desc="Done",box="[600,150][680,230]",click="true",focusable="true")
    timed=node(box="[10,130][790,300]",children=node(text="1",box="[20,150][70,190]")+tcol+timer+tstart+tdone)
    utitle=node(text="DOTQAUntimed",box="[90,420][300,455]")
    unote=node(text="Tap to note this run",box="[90,460][300,500]")
    ucol=node(box="[80,410][360,530]",click="true",focusable="true",children=utitle+unote)
    ustart=node(desc="Start",box="[500,420][580,500]",click="true",focusable="true")
    udone=node(desc="Done",box="[600,420][680,500]",click="true",focusable="true")
    untimed=node(box="[10,400][790,550]",children=node(text="2",box="[20,420][70,460]")+ucol+ustart+udone)
    reader1=node(text="Read full step 1",box="[10,310][790,370]",click="true",focusable="true")
    reader2=node(text="Read full step 2",box="[10,560][790,620]",click="true",focusable="true")
    oldcard=node(box="[0,0][800,900]",children=header+timed+untimed)
    currentcard=node(box="[0,0][800,900]",children=header+timed+reader1+untimed+reader2)
    assert pending_scope(document(oldcard),old=True)
    assert pending_scope(document(currentcard))
    reject(pending_scope,document(node(box="[0,0][800,900]",children=header)+node(box="[0,0][800,900]",children=timed+untimed)),False,True)
    reject(pending_scope,document(node(box="[0,0][800,900]",children=header+timed)+node(box="[0,0][800,900]",children=untimed)),False,True)
    reject(pending_scope,document(node(box="[0,0][800,900]",children=node(box="[10,10][790,120]",children=ctitle+hdelete)+progress+timed+untimed)),False,True)
    reject(pending_scope,document(oldcard.replace('content-desc="Start"','content-desc="Pause"',1)),False,True)
    reject(pending_scope,document(oldcard.replace(tdone,"")),False,True)
    reject(pending_scope,document(oldcard.replace(ucol,ucol+node(text="1m",box="[400,430][480,480]"))),False,True)
    reject(pending_scope,document(oldcard+node(desc="Start",box="[800,1000][900,1100]",click="true")),False,True)
    reject(pending_scope,document(oldcard),False,False)
    title=node(text="DOTQATimed",box="[100,100][300,140]")
    note=node(text="DOTQATimedNote",box="[100,150][300,190]")
    noteRow=node(box="[90,90][320,210]",click="true",focusable="true",children=title+note)
    assert note_row_candidate(document(noteRow)).kind=="NOTE_ROW"
    reject(note_row_candidate,document(title+note))
    reject(note_row_candidate,document(noteRow+node(click="true",box="[110,110][310,200]")))
    assert field_token(a)==field_token(focused_field(edit,"Paste the recipe text","DOTQARecipe"))
    print("STOVE_UI_LOCATOR_SOURCE_SELF_TEST=PASS")

if __name__ == "__main__":
    source_self_test()
