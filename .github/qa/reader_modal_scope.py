"""Pure geometry gate for the measured compact reader semantic wrapper."""
def contains(outer,inner):
    return (outer[0]<=inner[0]<inner[2]<=outer[2] and
            outer[1]<=inner[1]<inner[3]<=outer[3])

def compact_shape(width,height,scope,title,close_label,close_owner,
                  viewport,viewport_owned,empty_anchors,empty_owned,background):
    if type(width) is not int or type(height) is not int or width<=0 or height<=0:
        return False
    def rect(b):
        return (type(b) is tuple and len(b)==4 and all(type(x) is int for x in b)
                and contains((0,0,width,height),b))
    def inward(b):
        return rect(b) and 0<b[0]<b[2]<width and contains(scope,b)
    if (not rect(scope) or scope[0]!=0 or scope[2]!=width or
            not 0<scope[1]<scope[3]<height or background is not False):
        return False
    if not all(inward(b) for b in (title,close_label,close_owner)):
        return False
    if not contains(close_owner,close_label) or title[3]>close_owner[1]:
        return False
    if close_owner[2]-close_owner[0]>width*3//4 or close_owner[3]-close_owner[1]>height//4:
        return False
    if viewport is not None:
        if (viewport_owned is not True or not inward(viewport)
                or not title[3]<=viewport[1]<viewport[3]<=close_owner[1]):
            return False
    elif viewport_owned is not False:
        return False
    if empty_anchors is None:
        return viewport is not None and empty_owned is False
    if (empty_owned is not True or type(empty_anchors) is not tuple or len(empty_anchors)!=2
            or not all(inward(b) for b in empty_anchors)):
        return False
    name,empty=empty_anchors
    if not title[3]<=name[1]<name[3]<=empty[1]<empty[3]<=close_owner[1]:
        return False
    if viewport is not None and not all(contains(viewport,b) for b in empty_anchors):
        return False
    return True

def close_lineage(chain):
    """Nearest exact same-package clickable owner; disabled is never skipped."""
    if (type(chain) is not tuple or not 1<=len(chain)<=3 or
        any(type(row) is not tuple or len(row)!=4 for row in chain) or
        sum(row[1] is True for row in chain)!=1):
        return False
    for owned,intended,clickable,enabled in chain:
        if (owned is not True or type(intended) is not bool or
                clickable not in ("true","false") or enabled not in ("true","false")):
            return False
        if clickable=="true":
            return intended is True and enabled=="true"
    return False

def only_close_clickable(nodes):
    """All exposed nodes must be owned; only intended enabled Close is clickable."""
    if (type(nodes) is not tuple or not nodes or
        any(type(row) is not tuple or len(row)!=4 for row in nodes) or
        sum(row[1] is True for row in nodes)!=1):
        return False
    for owned,intended,clickable,enabled in nodes:
        if (owned is not True or type(intended) is not bool or
                clickable not in ("true","false") or enabled not in ("true","false")):
            return False
        if intended:
            if clickable!="true" or enabled!="true":
                return False
        elif clickable!="false":
            return False
    return True
