"""Discover JUnit 4 cases directly from the test artifacts produced by Gradle."""
import zipfile


class ClassReader:
    def __init__(self, raw):
        self.raw, self.pos = raw, 0

    def take(self, size):
        data = self.raw[self.pos:self.pos + size]
        if len(data) != size:
            raise ValueError("Truncated JVM class")
        self.pos += size
        return data

    def number(self, size):
        return int.from_bytes(self.take(size), "big")


def junit_class(raw):
    r = ClassReader(raw)
    if r.number(4) != 0xCAFEBABE:
        raise ValueError("Invalid JVM test class")
    r.take(4)
    constants = [None] * r.number(2)
    idx = 1
    while idx < len(constants):
        tag = r.number(1)
        if tag == 1:
            constants[idx] = r.take(r.number(2)).decode("utf-8", errors="replace")
        elif tag == 7:
            constants[idx] = r.number(2)
        elif tag in (5, 6):
            r.take(8)
            idx += 1
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
            r.take(4)
        elif tag in (8, 16, 19, 20):
            r.take(2)
        elif tag == 15:
            r.take(3)
        else:
            raise ValueError(f"Unknown JVM constant tag {tag}")
        idx += 1

    def attrs(reader):
        for _ in range(reader.number(2)):
            yield constants[reader.number(2)], reader.take(reader.number(4))

    def annotation(reader):
        name = constants[reader.number(2)]
        for _ in range(reader.number(2)):
            reader.take(2)
            element(reader)
        return name

    def element(reader):
        tag = reader.take(1)
        if tag == b"@":
            annotation(reader)
        elif tag == b"[":
            for _ in range(reader.number(2)):
                element(reader)
        else:
            reader.take(4 if tag == b"e" else 2)

    def annotations(attributes):
        result = set()
        for name, value in attributes:
            if name == "RuntimeVisibleAnnotations":
                a = ClassReader(value)
                result.update(annotation(a) for _ in range(a.number(2)))
        return result

    flags = r.number(2)
    name = constants[constants[r.number(2)]].replace("/", ".")
    parent = r.number(2)
    parent = constants[constants[parent]].replace("/", ".") if parent else None
    r.take(2 * r.number(2))
    for _ in range(r.number(2)):
        r.take(6)
        list(attrs(r))
    tests = []
    for _ in range(r.number(2)):
        r.take(2)
        method = constants[r.number(2)]
        r.take(2)
        if "Lorg/junit/Test;" in annotations(attrs(r)):
            tests.append(method)
    if "Lorg/junit/runner/RunWith;" in annotations(attrs(r)) or parent == "junit.framework.TestCase":
        raise ValueError(f"Native discovery requires explicit support for the runner used by {name}")
    return name, parent, not bool(flags & 0x0600), tests


PICTURE = "com.mindtravel.reduction.checks.desktopwindows.integration.model.PictureReturnLiveTest"


def discover(base, classpath, child):
    classes = {}
    for row in classpath:
        if row["role"] != "tests":
            continue
        with zipfile.ZipFile(child(base, row["path"])) as jar:
            for name in jar.namelist():
                if not name.endswith(".class") or name.startswith("META-INF/"):
                    continue
                qualified, parent, concrete, tests = junit_class(jar.read(name))
                if qualified in classes:
                    raise ValueError(f"Duplicate class in native test outputs: {qualified}")
                classes[qualified] = (parent, concrete, tests, row["component"])

    def methods(q):
        parent, _, tests, _ = classes[q]
        return set(tests) | (methods(parent) if parent in classes else set())

    suite = []
    for name, (_, concrete, _, owner) in sorted(classes.items()):
        cases = sorted(methods(name))
        if concrete and cases:
            suite.append({"name": name, "owner": owner, "methods": cases, "tests": len(cases),
                          "lane": "picture" if name == PICTURE else "offline"})
    return suite
