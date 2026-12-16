package internal.distribution;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.zip.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

final class Thumbnails {
    // 不向浏览器提供包内原图。读取像素前限制文件和尺寸，重编码后去除元数据。
    static byte[] read(Path file, String entry) {
        if (entry == null) return null;
        try (var zip = new ZipFile(file.toFile())) {
            var image = zip.getEntry(entry);
            if (image == null || image.getSize() <= 0 || image.getSize() > 4 * 1024 * 1024) return null;
            byte[] encoded;
            try (var data = zip.getInputStream(image)) {
                encoded = data.readNBytes(4 * 1024 * 1024 + 1);
            }
            if (encoded.length != image.getSize()) return null;
            boolean apple = encoded.length > 16 && ByteBuffer.wrap(encoded).getInt(12) == 0x43674249;
            if (apple) encoded = applePng(encoded);
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(encoded))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) return null;
                var reader = readers.next();
                try {
                    String format = reader.getFormatName();
                    if (!format.equalsIgnoreCase("png") && !format.equalsIgnoreCase("jpeg")) return null;
                    reader.setInput(input, true, true);
                    int width = reader.getWidth(0), height = reader.getHeight(0);
                    if (width < 1 || height < 1 || width > 2048 || height > 2048) return null;
                    var pixels = reader.read(0);
                    if (apple) restoreChannels(pixels);
                    return scale(pixels, 144);
                } finally {
                    reader.dispose();
                }
            }
        } catch (IOException | RuntimeException optionalIcon) {
            // 部分 Apple 优化图标和 Android 图标无法按普通位图读取，使用默认图标。
            return null;
        }
    }

    private static byte[] scale(BufferedImage image, int size) throws IOException {
        var out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        var graphics = out.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(image, 0, 0, size, size, null);
        } finally {
            graphics.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        return ImageIO.write(out, "png", bytes) ? bytes.toByteArray() : null;
    }

    // 旧版自动上传脚本最多读取 64 KiB。仅压缩回执中的大缩略图，保留原版本图标。
    static String forReceipt(byte[] png) {
        try {
            if (png.length > 36 * 1024) {
                var pixels = ImageIO.read(new ByteArrayInputStream(png));
                if (pixels == null) return null;
                png = scale(pixels, 88);
            }
            return png == null ? null : Base64.getEncoder().encodeToString(png);
        } catch (IOException | RuntimeException unreadable) {
            // 图标异常不应使已经成功的上传被报告为失败。
            return null;
        }
    }

    // 部分 Xcode 导出包以 CgBI 保存图标。它的 IDAT 使用无 zlib 头的压缩流，像素为预乘 BGRA。
    private static byte[] applePng(byte[] encoded) throws IOException {
        var source = ByteBuffer.wrap(encoded);
        if (source.getLong() != 0x89504e470d0a1a0aL) throw new IOException();
        var header = new byte[13];
        var compressed = new ByteArrayOutputStream();
        while (source.remaining() >= 12) {
            int size = source.getInt(), type = source.getInt();
            if (size < 0 || size > source.remaining() - 4) throw new IOException();
            if (type == 0x49484452 && size == header.length) source.get(header);
            else {
                if (type == 0x49444154) compressed.write(encoded, source.position(), size);
                source.position(source.position() + size);
            }
            source.getInt();
        }
        var info = ByteBuffer.wrap(header);
        int width = info.getInt(), height = info.getInt();
        if (width < 1 || width > 1024 || height < 1 || height > 1024 || header[8] != 8
                || header[9] != 6 || header[12] != 0) throw new IOException();
        int expected = (4 * width + 1) * height;
        var deflated = new ByteArrayOutputStream();
        var inflater = new Inflater(true);
        try (var raw = new InflaterInputStream(new ByteArrayInputStream(compressed.toByteArray()), inflater);
                var output = new DeflaterOutputStream(deflated)) {
            var data = raw.readNBytes(expected + 1);
            if (data.length != expected) throw new IOException();
            output.write(data);
        } finally {
            inflater.end();
        }
        var result = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(result)) {
            out.write(encoded, 0, 8);
            chunk(out, "IHDR", header);
            chunk(out, "IDAT", deflated.toByteArray());
            chunk(out, "IEND", new byte[0]);
        }
        return result.toByteArray();
    }

    private static void chunk(DataOutputStream out, String type, byte[] data) throws IOException {
        byte[] ascii = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var crc = new CRC32();
        crc.update(ascii);
        crc.update(data);
        out.writeInt(data.length);
        out.write(ascii);
        out.write(data);
        out.writeInt((int) crc.getValue());
    }

    private static void restoreChannels(BufferedImage image) {
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int pixel = image.getRGB(x, y), alpha = pixel >>> 24;
                if (alpha == 0) continue;
                int red = Math.min(255, (pixel & 255) * 255 / alpha);
                int green = Math.min(255, ((pixel >>> 8) & 255) * 255 / alpha);
                int blue = Math.min(255, ((pixel >>> 16) & 255) * 255 / alpha);
                image.setRGB(x, y, (alpha << 24) | (red << 16) | (green << 8) | blue);
            }
        }
    }
}
