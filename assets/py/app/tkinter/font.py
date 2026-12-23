"""font：只保留名字，字号换算交给渲染层。"""


class Font:
    def __init__(self, root=None, font=None, size=None, family=None, **kw):
        self.family = family or "Courier"
        self.size = size or 12

    def actual(self, key=None):
        d = {"family": self.family, "size": self.size, "weight": "normal"}
        return d.get(key, d) if key else d

    def configure(self, **kw):
        if "size" in kw:
            self.size = kw["size"]


def families(*a, **k):
    return ("Courier",)
