"""Private GTK client for the isolated compositor test."""
from pathlib import Path
import os
import gi

gi.require_version("Gtk", "4.0")
from gi.repository import Gtk, GLib

runtime = Path(os.environ["XDG_RUNTIME_DIR"])
window = Gtk.Window(title="Anland input test")
window.set_default_size(420, 260)
entry = Gtk.Entry()
window.set_child(entry)
loop = GLib.MainLoop()


def mark(name, value=""):
    (runtime / name).write_text(value)


def receive(clipboard, result):
    value = clipboard.read_text_finish(result)
    if value:
        mark("clipboard", value)


def read_clipboard(clipboard):
    if clipboard.get_formats().contain_mime_type("text/plain;charset=utf-8"):
        clipboard.read_text_async(None, receive)


click = Gtk.GestureClick()
click.set_propagation_phase(Gtk.PropagationPhase.CAPTURE)
click.connect("pressed", lambda *args: mark("clicked"))
window.add_controller(click)
touch = Gtk.GestureClick()
touch.set_touch_only(True)
touch.set_propagation_phase(Gtk.PropagationPhase.CAPTURE)
touch.connect("pressed", lambda *args: mark("touched"))
window.add_controller(touch)
entry.connect("changed", lambda widget: mark("entry", widget.get_text()))
window.get_clipboard().connect("changed", read_clipboard)
window.present()
entry.grab_focus()
window.connect("notify::is-active", lambda w, _: mark("focused") if w.is_active() else None)
if window.is_active():
    mark("focused")
loop.run()
