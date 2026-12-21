package com.aiops.aiopscopilot.service.chat;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.jspecify.annotations.NullMarked;
import org.springframework.web.multipart.MultipartFile;

import com.aiops.aiopscopilot.common.exception.BusinessException;

/**
 * 图片落盘前的统一入口：只接受 JPG/PNG，PNG 原样保存，其他格式无损转 PNG。
 * <p>
 * 此前实现按 0.9 质量重编码成 JPEG，助手头像会永久带上有损压缩痕迹。
 * 现在不再缩分辨率：用户上传的原图尺寸就是长期保存的尺寸，避免二次缩放变糊。
 * 只在服务端做格式归一化，PNG 分支不经过 ImageIO 重编码，字节级保留原图。
 */
@NullMarked
final class ImageStorageSupport {

    /** 单张 13MB：按用户要求统一上限，前端和后端使用同一个数 */
    static final long MAX_UPLOAD_BYTES = 13L * 1024 * 1024;
    /** 解压炸弹保护：4000 万像素 ≈ 8000×5000 */
    static final long MAX_SOURCE_PIXELS = 40_000_000L;
    static final String PNG_EXTENSION = "png";

    private ImageStorageSupport() {
    }

    /**
     * 已校验、已归一化的图片。
     *
     * @param bytes       落盘字节；原 PNG 时与原文件完全一致
     * @param width       实际保存的宽（EXIF 方向已纠正后）
     * @param height      实际保存的高
     * @param originalPng 是否直接保留了用户上传的 PNG 原始字节
     */
    record PreparedImage(byte[] bytes, int width, int height, boolean originalPng) {
    }

    static PreparedImage prepare(MultipartFile upload) {
        byte[] raw;
        try {
            raw = upload.getBytes();
        } catch (IOException e) {
            throw new BusinessException(400, "图片读取失败，请换一张 JPG/PNG 图片");
        }
        if (raw.length == 0) {
            throw new BusinessException(400, "请选择一张图片");
        }
        if (raw.length > MAX_UPLOAD_BYTES) {
            throw new BusinessException(400, "图片不能超过 13MB");
        }

        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(raw))) {
            if (iis == null) {
                throw new BusinessException(400, "无法识别的图片格式，请换一张 JPG/PNG 图片");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new BusinessException(400, "无法识别的图片格式，请换一张 JPG/PNG 图片");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if ((long) width * height > MAX_SOURCE_PIXELS) {
                    throw new BusinessException(400, "图片分辨率过大（最多 4000 万像素）");
                }
                String format = reader.getFormatName().toLowerCase(java.util.Locale.ROOT);
                // 先解码一次验证文件没有损坏；PNG 分支随后直接写原始字节，不重编码
                BufferedImage image = reader.read(0);
                if (image == null || image.getWidth() <= 0 || image.getHeight() <= 0) {
                    throw new BusinessException(400, "无法识别的图片格式，请换一张 JPG/PNG 图片");
                }
                if ("png".equals(format)) {
                    return new PreparedImage(raw, width, height, true);
                }

                // JPG/BMP/GIF 等有损或非目标格式：保留原始尺寸，按 EXIF 方向纠正后无损写 PNG
                BufferedImage oriented = applyOrientation(image, exifOrientation(raw));
                byte[] png = encodePng(oriented);
                return new PreparedImage(png, oriented.getWidth(), oriented.getHeight(), false);
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new BusinessException(400, "图片读取失败，请换一张 JPG/PNG 图片");
        }
    }

    /** PNG writer 无损；统一成 RGB/ARGB，避免灰度/索引色在部分查看器里偏色 */
    private static byte[] encodePng(BufferedImage image) throws IOException {
        int type = image.getColorModel().hasAlpha()
                ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        BufferedImage target = new BufferedImage(image.getWidth(), image.getHeight(), type);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(image, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(target, "png", out)) {
            throw new IOException("PNG writer 不可用");
        }
        return out.toByteArray();
    }

    /**
     * 读取 JPEG 的 EXIF Orientation（1~8）。前端不再用 canvas 转码，手机竖拍图的方向
     * 必须在服务端纠正，否则照片会被保存成横的。
     */
    static int exifOrientation(byte[] data) {
        if (data.length < 4 || (data[0] & 0xFF) != 0xFF || (data[1] & 0xFF) != 0xD8) {
            return 1;
        }
        int pos = 2;
        while (pos + 4 <= data.length) {
            if ((data[pos] & 0xFF) != 0xFF) {
                pos++;
                continue;
            }
            int marker = data[pos + 1] & 0xFF;
            // 无长度的独立标记：RSTn / SOI / TEM
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                pos += 2;
                continue;
            }
            if (marker == 0xD9 || marker == 0xDA) {
                break;
            }
            int length = readU16BigEndian(data, pos + 2);
            if (length < 2 || pos + 2 + length > data.length) {
                break;
            }
            int end = pos + 2 + length;
            if (marker == 0xE1 && length >= 8
                    && data[pos + 4] == 'E' && data[pos + 5] == 'x'
                    && data[pos + 6] == 'i' && data[pos + 7] == 'f'
                    && data[pos + 8] == 0 && data[pos + 9] == 0) {
                int orientation = parseTiffOrientation(data, pos + 10, end);
                if (orientation >= 1 && orientation <= 8) {
                    return orientation;
                }
            }
            pos = end;
        }
        return 1;
    }

    /** EXIF APP1 里的 TIFF/IFD0：只读 Orientation(0x0112) 一个标签 */
    private static int parseTiffOrientation(byte[] data, int start, int end) {
        if (start + 8 > end) {
            return 1;
        }
        boolean little;
        if (data[start] == 'I' && data[start + 1] == 'I') {
            little = true;
        } else if (data[start] == 'M' && data[start + 1] == 'M') {
            little = false;
        } else {
            return 1;
        }
        if (readU16(data, start + 2, little) != 42) {
            return 1;
        }
        long ifdOffset = readU32(data, start + 4, little);
        if (ifdOffset < 8 || start + (int) ifdOffset + 2 > end) {
            return 1;
        }
        int ifd = start + (int) ifdOffset;
        int count = readU16(data, ifd, little);
        for (int i = 0; i < count; i++) {
            int entry = ifd + 2 + i * 12;
            if (entry + 12 > end) {
                break;
            }
            int tag = readU16(data, entry, little);
            if (tag != 0x0112) {
                continue;
            }
            int type = readU16(data, entry + 2, little);
            long components = readU32(data, entry + 4, little);
            if (type == 3 && components >= 1) {
                return readU16(data, entry + 8, little);
            }
        }
        return 1;
    }

    /** 按 EXIF Orientation 旋转/镜像；只处理 1~8，未知值按原图 */
    private static BufferedImage applyOrientation(BufferedImage source, int orientation) {
        if (orientation <= 1 || orientation > 8) {
            return source;
        }
        int width = source.getWidth();
        int height = source.getHeight();
        boolean swap = orientation >= 5;
        int targetWidth = swap ? height : width;
        int targetHeight = swap ? width : height;
        int type = source.getColorModel().hasAlpha()
                ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        BufferedImage target = new BufferedImage(targetWidth, targetHeight, type);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY);
            switch (orientation) {
                case 2 -> {
                    graphics.translate(width, 0);
                    graphics.scale(-1, 1);
                }
                case 3 -> {
                    graphics.translate(width, height);
                    graphics.rotate(Math.PI);
                }
                case 4 -> {
                    graphics.translate(0, height);
                    graphics.scale(1, -1);
                }
                case 5 -> graphics.transform(new AffineTransform(0, 1, 1, 0, 0, 0));
                case 6 -> {
                    graphics.translate(height, 0);
                    graphics.rotate(Math.PI / 2);
                }
                case 7 -> graphics.transform(new AffineTransform(0, -1, -1, 0, height, width));
                case 8 -> {
                    graphics.translate(0, width);
                    graphics.rotate(-Math.PI / 2);
                }
                default -> {
                }
            }
            graphics.drawImage(source, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    private static int readU16BigEndian(byte[] data, int pos) {
        if (pos + 2 > data.length) {
            return 0;
        }
        return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    }

    private static int readU16(byte[] data, int pos, boolean little) {
        if (pos + 2 > data.length) {
            return 0;
        }
        int a = data[pos] & 0xFF;
        int b = data[pos + 1] & 0xFF;
        return little ? (b << 8) | a : (a << 8) | b;
    }

    private static long readU32(byte[] data, int pos, boolean little) {
        if (pos + 4 > data.length) {
            return 0;
        }
        long a = data[pos] & 0xFF;
        long b = data[pos + 1] & 0xFF;
        long c = data[pos + 2] & 0xFF;
        long d = data[pos + 3] & 0xFF;
        return little
                ? (d << 24) | (c << 16) | (b << 8) | a
                : (a << 24) | (b << 16) | (c << 8) | d;
    }
}
