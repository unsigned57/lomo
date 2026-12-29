package com.lomo.benchmark;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.ParcelFileDescriptor;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** A text-only share also opens the chooser. Verify each new image outside the timed block. */
final class ShareCardEvidence {
    private static final Pattern CARD =
            Pattern.compile("cache/shared_memos/memo_share_[0-9a-f-]{36}\\.png");

    private final Set<String> observed = publishedCards();
    private boolean pending;

    void chooserOpened() {
        if (pending) throw new IllegalStateException("unverified previous image share");
        pending = true;
    }

    void verifyPreviousShare() {
        if (!pending) return;
        Set<String> added = publishedCards();
        added.removeAll(observed);
        if (added.size() != 1) {
            throw new IllegalStateException("expected one new share card, found " + added.size());
        }
        String file = added.iterator().next();
        requirePng(file);
        observed.add(file);
        pending = false;
    }

    private static Set<String> publishedCards() {
        String output = LomoMacrobenchmark.runAsTarget(
                "test ! -L cache/shared_memos; if [ -d cache/shared_memos ]; then "
                        + "find cache/shared_memos -maxdepth 1 -type f -name \"memo_share_*.png\"; fi");
        Set<String> names = new HashSet<>();
        if (!output.isEmpty()) {
            for (String path : output.split("\\n")) {
                if (!CARD.matcher(path).matches() || !names.add(path)) {
                    throw new IllegalStateException("invalid share card filename");
                }
            }
        }
        return names;
    }

    private static void requirePng(String file) {
        ParcelFileDescriptor pipe = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .executeShellCommand("run-as " + LomoMacrobenchmark.TARGET_PACKAGE + " cat " + file);
        try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(pipe)) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            Bitmap image = BitmapFactory.decodeStream(input, null, options);
            if (image == null) throw new IllegalStateException("could not decode the shared image");
            image.recycle();
            if (!"image/png".equals(options.outMimeType)) {
                throw new IllegalStateException("expected a PNG share card, got " + options.outMimeType);
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not read the shared image", error);
        }
    }
}
