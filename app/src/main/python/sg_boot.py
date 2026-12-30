# Starts the upstream Save Garage engine in the app process, in its file-in/file-out web-edit mode.
import os
import sys
import threading
import traceback

_error = ''


def start(root, data, port):
    global _error
    try:
        os.environ['SAVEGARAGE_WEBEDIT'] = '1'
        os.environ['SAVEGARAGE_HOST'] = '127.0.0.1'
        os.environ['SAVEGARAGE_PORT'] = str(port)
        os.environ['SAVEGARAGE_NO_BROWSER'] = '1'
        os.environ['SAVEGARAGE_HTTP'] = 'python'
        os.environ['SAVEGARAGE_NETIFS'] = '1'
        os.environ['SAVEGARAGE_INPROC'] = '1'
        os.environ['SAVEGARAGE_DATA'] = data
        for p in (os.path.join(root, 'engine'), os.path.join(root, 'engine', 'workers'), os.path.join(root, 'vendor')):
            if p not in sys.path:
                sys.path.insert(0, p)
        sys.argv = ['savegarage', '--no-browser']
        import app
        app.PORT = int(port)          # the app module may already be imported on an activity restart
        app.UPDATER.auto = False      # no self-updates on Android
        # The upstream web-edit gate refuses every /api/platform/ call, which is where the page's own upload flow
        # (inspect a chosen save, open one of its saves) goes; only those offline endpoints are added back. Export,
        # download, key installation/fetch and every other /api/platform or /api/xbox path stay refused.
        app.WEBEDIT_BLOCK = tuple(p for p in app.WEBEDIT_BLOCK if p != '/api/platform/')
        app.WEBEDIT_ALLOW = app.WEBEDIT_ALLOW | frozenset((
            '/api/platform/status', '/api/platform/inspect', '/api/platform/open',
        ))
        app.main()
    except BaseException:
        _error = traceback.format_exc()
        raise


def start_thread(root, data, port):
    t = threading.Thread(target=start, args=(root, data, port), name='save-garage', daemon=True)
    t.start()
    return True


def error():
    return _error
