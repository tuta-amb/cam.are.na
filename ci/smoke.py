"""Disposable emulator. Prod opens sign-in; the isolated preview package drives fixture media only."""
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

APK = Path('apk/app-smoke.apk') if len(sys.argv) == 1 else Path('preview/app-smoke.apk')
PKG = 'lol.stag.camarena'
DEST = Path('screens')
DEST.mkdir(exist_ok=True)


def adb(*args):
    return subprocess.run(('adb', *args), check=True, timeout=30, capture_output=True).stdout


def nodes():
    try:
        adb('shell', 'uiautomator', 'dump', '/sdcard/cam-ui.xml')
        return list(ET.fromstring(adb('exec-out', 'cat', '/sdcard/cam-ui.xml')).iter('node'))
    except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
        return []


def point(n):
    x1, y1, x2, y2 = (int(i) for i in re.findall(r'\d+', n.get('bounds')))
    return (x1+x2)//2, (y1+y2)//2


def node(*labels):
    for _ in range(16):
        ns = nodes()
        for n in ns:
            if n.get('text') in labels or n.get('content-desc') in labels:
                return n
        if any("isn't responding" in n.get('text','') for n in ns):
            wait = next((n for n in ns if n.get('text') == 'Wait'), None)
            if wait is not None:
                adb('shell', 'input', 'tap', *map(str,point(wait)))
        time.sleep(.3)
    shot("failure")
    raise AssertionError((labels, [(n.get('text'),n.get('content-desc')) for n in ns]))


def tap(*labels):
    adb('shell', 'input', 'tap', *map(str, point(node(*labels))))


def menu_has(label):
    return any(n.get('text') == label for n in nodes())


def checking_while_sending():
    # The first file is still being verified while the second one sends.
    for _ in range(30):
        texts = [n.get('text','') for n in nodes()]
        if 'Checking original' in texts and any(t.endswith('MiB/s') for t in texts):
            return
        time.sleep(.2)
    shot('failure')
    raise AssertionError(('no overlap', texts))


def removed_without_prompt():
    # The confirmation snackbar is too brief to rely on. The results screen is only readable with no
    # system dialog over it, and loses its removal controls once the files are gone.
    for _ in range(30):
        texts = [n.get('text','') for n in nodes()]
        if 'Open channel' in texts and not any(t.startswith(('Trash ', 'Removing ')) for t in texts):
            return
        time.sleep(.3)
    shot('failure')
    raise AssertionError(('not removed without a prompt', texts))


def shot(name):
    image = adb('exec-out', 'screencap', '-p')
    assert image.startswith(b'\x89PNG\r\n\x1a\n')
    (DEST / f'{name}.png').write_bytes(image)


def failure(kind, exc, trace):
    try:
        shot('failure')
    except (OSError, subprocess.SubprocessError, AssertionError):
        pass
    try:
        print(adb('logcat', '-d', '-t', '200', '-s', 'AndroidRuntime', 'CamFormatCheck', 'System.err').decode(), file=sys.stderr)
    except (OSError, subprocess.SubprocessError, AssertionError):
        pass
    sys.__excepthook__(kind, exc, trace)


sys.excepthook = failure

def launch(pkg):
    adb('shell','am','start','-W','-n',f'{pkg}/lol.stag.camarena.MainActivity')


adb('shell','wm','dismiss-keyguard')
adb('shell','settings','put','global','hide_error_dialogs','1')
if len(sys.argv) == 1:
    adb('install','-r',str(APK))
    launch(PKG)
    node('Sign in with Are.na')
    shot('01-sign-in')
    # The exact path resolves to the cam.are.na activity when the package is explicitly scoped.
    resolution = adb('shell','cmd','package','resolve-activity','--brief','-a','android.intent.action.VIEW','-d',
        'https://tuta-amb.github.io/cam.are.na/oauth-callback','-p',PKG).decode()
    assert 'MainActivity' in resolution, resolution
    for url, should_handle in (
        ('cam.are.na://oauth', True),
        ('cam.are.na://oauth/extra', True),  # manifest dispatches; app then rejects the path
        ('https://tuta-amb.github.io/cam.are.na/', False),
        ('https://tuta-amb.github.io/cam.are.na/oauth-callback.html', False),
    ):
        actual = adb('shell','cmd','package','resolve-activity','--brief','-a','android.intent.action.VIEW','-d',url,'-p',PKG).decode()
        assert ('MainActivity' in actual) == should_handle, (url, actual)
    for url in ('https://tuta-amb.github.io/cam.are.na/oauth-callback?state=unrequested', 'cam.are.na://oauth?state=unrequested'):
        adb('shell','am','start','-W','-a','android.intent.action.VIEW','-d',url,'-p',PKG)
        node('Sign in with Are.na')
else:
    pkg = PKG + '.preview'
    adb('install','-r',str(APK))
    for permission in ('READ_MEDIA_IMAGES','READ_MEDIA_VIDEO','ACCESS_MEDIA_LOCATION','POST_NOTIFICATIONS'):
        adb('shell','pm','grant',pkg,'android.permission.' + permission)
    launch(pkg)
    labels = ['PXL_20261210_104901914.MP.jpg','PXL_20261210_104920010.jpg']
    node('Camera')
    formats = adb('logcat', '-d', '-s', 'CamFormatCheck').decode()
    for ext in ('heic', 'heif', 'avif', 'jxl', 'ico', 'dib.ico'):
        fixture = 'cover-dib.ico' if ext == 'dib.ico' else f'cover.{ext}'
        assert f'Verified {fixture}: MediaStore, JPEG, EPUB' in formats, formats
    assert 'Verified uploaded history and manual recheck' in formats, formats
    remux = [line.split('Remux ', 1)[1] for line in formats.splitlines() if 'Remux ' in line]
    print('\n'.join(remux))
    for name in ('h264-aac', 'hevc-opus', 'av1-opus', 'vp9-opus', 'chapters'):
        assert f'converted {name}.mkv' in remux, formats
    for name in ('subs', 'two-audio', 'attachment', 'mp3', 'custom-tag'):
        assert any(line.startswith(f'refused {name}.mkv:') for line in remux), formats
    adb('pull', f'/sdcard/Android/data/{pkg}/files/converted', str(DEST / 'converted'))
    if sys.argv[1] == 'preview':
        tap('More'); node('Appearance'); shot('02b-menu')
        assert not menu_has('Photo access'), 'full access must not offer Photo access'
        tap('Appearance'); tap('Dark'); tap('Black (OLED)')
        node('Gallery density'); shot('02c-appearance')
        tap('5 across'); adb('shell','input','keyevent','4'); tap('All'); node('Date range'); shot('03b-five-across')
        tap('Back'); tap('More'); tap('Appearance'); tap('3 across'); adb('shell','input','keyevent','4'); tap('All'); node('Date range'); shot('03c-three-across')
        tap('Back'); tap('Travel'); node('Date range'); tap('scan.jp2'); shot('03d-unsupported')
        assert not any(n.get('text') == 'Choose channel' for n in nodes()), 'a refused format must not be selectable'
        tap('Back'); tap('More'); tap('Appearance'); tap('4 across')
        adb('shell','input','keyevent','4')
        node('Collections'); shot('02-collections')
        tap('All'); node('Date range'); shot('03-all')
        tap('Editions'); node('2 total'); shot('04-editions')
        tap('Collapse editions'); tap('Date range'); node('Previous month'); node('Add'); shot('05-date-range')
        adb('shell','input','keyevent','4')
        for label in labels:
            tap(label)
        tap('Choose channel'); node('Field notes'); shot('06-channel')
        tap('Field notes'); tap('Upload'); node('Uploading'); shot('07-upload')
        checking_while_sending(); shot('07b-checking-original')
        node('Open channel'); shot('08-results')
        # Media management is offered once; declining leaves removal exactly as before.
        tap('Delete forever'); node('Not now'); shot('08b-media-prompt'); tap('Not now')
        node('This can\'t be undone'); shot('09-delete-confirm')
        tap('Cancel')
        tap('Trash 2 from device'); node('Don\u2019t allow', 'Don\'t allow', 'Deny'); shot('09b-system-trash-prompt')
        tap('Don\u2019t allow', 'Don\'t allow', 'Deny')
        # With the special access granted, the same action finishes with no system prompt.
        adb('shell','appops','set',pkg,'MANAGE_MEDIA','allow')
        tap('Trash 2 from device'); removed_without_prompt(); shot('09c-trashed-silently')

    else:
        # "Selected photos only": Photo access is offered, opens the system prompt, then goes away.
        adb('shell','pm','grant',pkg,'android.permission.READ_MEDIA_VISUAL_USER_SELECTED')
        for permission in ('READ_MEDIA_IMAGES','READ_MEDIA_VIDEO'):
            adb('shell','pm','revoke',pkg,'android.permission.' + permission)
        adb('shell','am','force-stop',pkg)
        launch(pkg)
        node('Collections'); tap('More'); node('Photo access'); shot('00a-limited-menu')
        tap('Photo access'); node('Allow all'); shot('00b-system-prompt')
        tap('Allow all'); node('Collections'); tap('More'); node('Appearance'); shot('00c-full-menu')
        assert not menu_has('Photo access'), 'Photo access must go away once access is full'
        adb('shell','input','keyevent','4')
        adb('shell','pm','grant',pkg,'android.permission.ACCESS_MEDIA_LOCATION')
        # This half needs two uploaded files and the same theme as the first half.
        tap('More'); tap('Appearance'); tap('Dark'); tap('Black (OLED)')
        adb('shell','input','keyevent','4')
        tap('All'); node('Date range')
        for label in labels:
            tap(label)
        tap('Choose channel'); tap('Field notes'); tap('Upload'); node('Open channel')
        tap('Back'); tap('Back')
        node('Collections'); tap('More'); tap('Account'); tap('Uploaded history'); node('2 saved paths'); shot('10-uploaded-history')
        adb('shell','input','keyevent','4')
        tap('All'); tap('More'); tap('Show already uploaded'); adb('shell','input','keyevent','4')
        tap(labels[0]); tap('PXL_20261208_170208114.jpg')
        node('1 too large · Will be skipped'); node('1 already uploaded · Will upload again'); shot('11-selection-warnings')
        tap('Choose channel'); tap('Field notes')
        node('1 too large · Will be skipped'); node('1 already uploaded · Will upload again'); shot('12-confirm-warnings')
        tap('Cancel'); tap('Back')
        tap('More'); node('Deselect all'); shot('12b-selection-menu'); tap('Deselect all'); tap('PXL_20261209_170208114.jpg')
        tap('Choose channel'); tap('Field notes'); tap('Upload')
        tap('Verify 1 file was successful'); node('Verifying'); node('Checking original'); shot('13-verification')
        node('Trash 1 from device'); shot('14-verified-results')
        # "Allow" opens Android's media management page; coming back without granting still removes as before.
        tap('Trash 1 from device'); tap('Allow')
        for _ in range(30):
            if any('manage media' in n.get('text','').lower() for n in nodes()):
                break
            time.sleep(.3)
        else:
            shot('failure')
            raise AssertionError('media management settings did not open')
        shot('14b-media-settings')
        adb('shell','input','keyevent','4')
        node('Don\u2019t allow', 'Don\'t allow', 'Deny'); shot('14c-still-prompts')
        tap('Don\u2019t allow', 'Don\'t allow', 'Deny')
