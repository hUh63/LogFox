#!/usr/bin/env python3
"""Rejects layouts that would throw at inflation time.

`You must supply a layout_width attribute` is a *runtime* crash: every View created by a
LayoutInflater needs both `android:layout_width` and `android:layout_height`, either on the
element itself or in the `style` it references. AAPT2 does not complain, so a single missing
attribute on a screen that is inflated at launch makes the app close right after the icon is
tapped - exactly what `fragment_logs.xml` did in 1.58+.

Usage: python3 scripts/check_layouts.py
Exit code 1 (with a list) when a layout is missing a required dimension.
"""

import os
import sys
import xml.etree.ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"

SKIP_TAGS = {
    "requestFocus",
    "tag",
    "data",
    "variable",
    "import",
    "merge",
}


def local_styles(root_dir):
    """style name -> (has layout_width, has layout_height), following local parents.

    Also returns a map for theme attributes that point at a style (`toolbarStyle` ->
    `Widget.LogFox.Toolbar`), because layouts may use `style="?toolbarStyle"`.
    """
    raw = {}
    attr_style = {}
    for dirpath, _, files in os.walk(root_dir):
        if "/res/values" not in dirpath:
            continue
        for name in files:
            if not name.endswith(".xml"):
                continue
            try:
                tree = ET.parse(os.path.join(dirpath, name))
            except ET.ParseError:
                continue
            for node in tree.getroot().iter():
                if node.tag == "item":
                    item_name = node.get("name")
                    item_value = (node.text or "").strip()
                    if item_name and item_value.startswith("@style/"):
                        attr_style[item_name] = item_value.split("/")[-1]
                    continue
                if node.tag != "style":
                    continue
                style = node
                style_name = style.get("name")
                if not style_name:
                    continue
                width = height = False
                for item in style:
                    if item.tag != "item":
                        continue
                    if item.get("name") == "android:layout_width":
                        width = True
                    if item.get("name") == "android:layout_height":
                        height = True
                parent = style.get("parent")
                raw[style_name] = (width, height, parent)

    resolved = {}

    def resolve(name, seen):
        if name in resolved:
            return resolved[name]
        if name in seen or name not in raw:
            return (False, False)
        seen.add(name)
        width, height, parent = raw[name]
        if parent and not (width and height):
            parent_width, parent_height = resolve(parent, seen)
            width = width or parent_width
            height = height or parent_height
        resolved[name] = (width, height)
        return resolved[name]

    for style_name in list(raw):
        resolve(style_name, set())

    return resolved, attr_style


def check_layout(path, styles, attr_styles):
    problems = []
    try:
        tree = ET.parse(path)
    except ET.ParseError as error:
        return [(path, "<file>", "XML does not parse: %s" % error)]

    def visit(element, is_root):
        tag = element.tag
        if tag in SKIP_TAGS:
            return
        if tag == "layout":  # data binding wrapper
            for child in element:
                visit(child, True)
            return
        if tag == "include":
            return

        width = element.get(ANDROID + "layout_width") is not None
        height = element.get(ANDROID + "layout_height") is not None

        style = element.get("style")
        if style:
            if style.startswith("?"):
                style_name = attr_styles.get(style[1:])
            else:
                style_name = style.split("/")[-1]
            if style_name:
                style_width, style_height = styles.get(style_name, (False, False))
                width = width or style_width
                height = height or style_height

        if not (width and height):
            element_id = element.get(ANDROID + "id") or "(no id)"
            missing = []
            if not width:
                missing.append("layout_width")
            if not height:
                missing.append("layout_height")
            problems.append((path, "<%s> %s" % (tag, element_id), "missing " + ", ".join(missing)))

        for child in element:
            visit(child, False)

    visit(tree.getroot(), True)
    return problems


def main():
    root_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    styles, attr_styles = local_styles(root_dir)

    problems = []
    for dirpath, dirnames, files in os.walk(root_dir):
        if "/build/" in dirpath or "/.git/" in dirpath:
            continue
        if "/res/layout" not in dirpath:
            continue
        for name in files:
            if name.endswith(".xml"):
                problems.extend(check_layout(os.path.join(dirpath, name), styles, attr_styles))

    if problems:
        print("Layouts that would crash at inflation time:")
        for path, element, reason in problems:
            print("  %s :: %s :: %s" % (os.path.relpath(path, root_dir), element, reason))
        print("\n%d problem(s). Every View needs layout_width and layout_height, either inline "
              "or in its style." % len(problems))
        return 1

    print("Layouts OK: every View has layout_width and layout_height.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
