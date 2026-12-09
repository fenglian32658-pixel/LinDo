"""Drive the shipped frontend in Ubuntu's system WebKitGTK using a local IPC fixture."""
import functools
import json
import sys
import threading
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import gi
gi.require_version("Gtk", "3.0")
gi.require_version("WebKit2", "4.1")
from gi.repository import GLib, Gtk, Pango, WebKit2


def main():
    handler = functools.partial(SimpleHTTPRequestHandler, directory="/site")
    with ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        manager = WebKit2.UserContentManager()
        manager.add_script(WebKit2.UserScript.new(
            Path(__file__).with_name("journey.js").read_text(),
            WebKit2.UserContentInjectedFrames.TOP_FRAME,
            WebKit2.UserScriptInjectionTime.START, None, None))
        manager.register_script_message_handler("testResult")
        view = WebKit2.WebView.new_with_user_content_manager(manager)
        window = Gtk.Window()
        window.set_default_size(1240, 820)
        window.add(view)
        window.show_all()
        layout = view.create_pango_layout("是0元的，还是29u的那个吗？")
        layout.set_font_description(Pango.FontDescription.from_string("Noto Sans CJK SC 14"))
        if layout.get_unknown_glyphs_count():
            raise AssertionError("Pango could not render the Chinese reply sample")

        passed = False

        def finish(_manager, message):
            nonlocal passed
            result = json.loads(message.get_js_value().to_string())
            passed = result.get("ok") is True
            print(result, flush=True)
            Gtk.main_quit()

        def fail(reason):
            print(f"WebKitGTK test failed: {reason}", file=sys.stderr, flush=True)
            Gtk.main_quit()
            return False

        manager.connect("script-message-received::testResult", finish)
        view.connect("web-process-terminated", lambda _, reason: fail(reason.value_nick))
        GLib.timeout_add_seconds(75, lambda: fail("no completion signal within 75 seconds"))
        print("WebKitGTK", WebKit2.get_major_version(), WebKit2.get_minor_version(), WebKit2.get_micro_version(), flush=True)
        view.load_uri(f"http://127.0.0.1:{server.server_port}/index.html")
        Gtk.main()
        return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
