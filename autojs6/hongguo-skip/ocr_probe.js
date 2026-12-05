'use strict';
log('=== ocr-probe3 start ===');
var img = images.read('/sdcard/ad_page.png');
if (!img) { log('no img'); exit(); }
var W = img.width, H = img.height;
log('img ' + W + 'x' + H + ' CROP_TOP_USED=0.60 bottomY=' + Math.round(H * 0.60));

function dumpBlocks(tag, r) {
    log(tag + ': len=' + r.length + ' typeof=' + typeof r + ' isArr=' + (r instanceof Array));
    for (var i = 0; i < r.length; i++) {
        var b = r[i];
        var t, lbl = '', bx = '';
        if (typeof b === 'string') { t = b; }
        else if (b && typeof b === 'object') {
            try { t = b.text; } catch (e) { t = '<no .text>'; }
            try { if (b.label) lbl = b.label; } catch (e) {}
            try {
                var bd = b.bounds || b.rect;
                if (bd) bx = '[' + bd.left + ',' + bd.top + ',' + bd.right + ',' + bd.bottom + ']';
            } catch (e) {}
        } else { t = '<' + typeof b + '>'; }
        log('  [' + i + '] t=[' + t + '] label=[' + lbl + '] bounds=' + bx);
    }
}

dumpBlocks('FULL', ocr.recognizeText(img));

var bottomY = Math.round(H * 0.60);
var clip = images.clip(img, 0, bottomY, W, H - bottomY);
dumpBlocks('BOTTOM(60%~)', ocr.recognizeText(clip));
clip.recycle();

img.recycle();
log('=== ocr-probe3 end ===');
