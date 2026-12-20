package com.khaled.gallery;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import org.opencv.android.OpenCVLoader;
import org.opencv.android.Utils;
import org.opencv.core.Core;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgproc.CLAHE;
import org.opencv.imgproc.Imgproc;

/** Gentle automatic enhancement: noise, local contrast, colour and sharpness. Never redraws faces. */
final class Enhancer {
    static Bitmap enhance(Context c, Uri uri, boolean strong) throws IOException {
        if (!OpenCVLoader.initLocal()) throw new IOException("OpenCV");
        Bitmap source = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(), uri),
                (decoder, info, src) -> {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    int big = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                    if (big > 4096) decoder.setTargetSize(info.getSize().getWidth() * 4096 / big,
                            info.getSize().getHeight() * 4096 / big);
                }).copy(Bitmap.Config.ARGB_8888, false);
        Mat rgba = new Mat(), rgb = new Mat(), clean = new Mat(), lab = new Mat(), blur = new Mat();
        List<Mat> channels = new ArrayList<>();
        try {
            Utils.bitmapToMat(source, rgba);
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB);
            Imgproc.bilateralFilter(rgb, clean, 5, 20, 5);
            Imgproc.cvtColor(clean, lab, Imgproc.COLOR_RGB2Lab);
            Core.split(lab, channels);
            CLAHE clahe = Imgproc.createCLAHE(strong ? 2.2 : 1.4, new Size(8, 8));
            clahe.apply(channels.get(0), channels.get(0));
            double colour = strong ? 1.15 : 1.08;
            for (int i = 1; i < 3; i++) channels.get(i).convertTo(channels.get(i), -1, colour, -128 * (colour - 1));
            Core.merge(channels, lab);
            Imgproc.cvtColor(lab, clean, Imgproc.COLOR_Lab2RGB);
            Imgproc.GaussianBlur(clean, blur, new Size(0, 0), 1.5);
            Core.addWeighted(clean, 1.4, blur, -0.4, 0, clean);
            Core.addWeighted(clean, strong ? 1 : 0.8, rgb, strong ? 0 : 0.2, 0, clean); // keep it natural
            Bitmap out = Bitmap.createBitmap(source.getWidth(), source.getHeight(), Bitmap.Config.ARGB_8888);
            Utils.matToBitmap(clean, out);
            return out;
        } finally {
            rgba.release(); rgb.release(); clean.release(); lab.release(); blur.release();
            for (Mat m : channels) m.release();
        }
    }

    /** Saves a new copy; the original is left untouched. */
    static void save(Context c, Bitmap bitmap) throws IOException {
        ContentResolver resolver = c.getContentResolver();
        ContentValues v = new ContentValues();
        v.put("_display_name", "enhanced_" + System.currentTimeMillis() + ".jpg");
        v.put("mime_type", "image/jpeg");
        v.put("relative_path", "Pictures/Enhanced");
        v.put("is_pending", 1);
        Uri target = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        if (target == null) throw new IOException("insert");
        try (OutputStream out = resolver.openOutputStream(target)) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) throw new IOException("write");
        } catch (IOException e) {
            resolver.delete(target, null, null);
            throw e;
        }
        ContentValues done = new ContentValues();
        done.put("is_pending", 0);
        resolver.update(target, done, null, null);
    }
}
