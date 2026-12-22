package com.camhub.app.media

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.convert
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceGray
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.create
import platform.Foundation.dataWithBytes
import platform.UIKit.NSBackgroundColorAttributeName
import platform.UIKit.NSFontAttributeName
import platform.UIKit.NSForegroundColorAttributeName
import platform.UIKit.UIColor
import platform.UIKit.UIFont
import platform.UIKit.UIGraphicsBeginImageContextWithOptions
import platform.UIKit.UIGraphicsEndImageContext
import platform.UIKit.UIGraphicsGetImageFromCurrentImageContext
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.drawAtPoint
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
actual object JpegTools {
    private fun decode(jpeg: ByteArray): UIImage? =
        if (jpeg.isEmpty()) null else UIImage.imageWithData(jpeg.usePinned { NSData.dataWithBytes(it.addressOf(0), jpeg.size.convert()) })

    actual fun luma(jpeg: ByteArray, w: Int, h: Int): ByteArray? = autoreleasepool {
        val image = decode(jpeg)?.CGImage ?: return@autoreleasepool null
        val out = ByteArray(w * h)
        out.usePinned { pin ->
            val gray = CGColorSpaceCreateDeviceGray()
            val ctx = CGBitmapContextCreate(pin.addressOf(0), w.convert(), h.convert(), 8u, w.convert(), gray, CGImageAlphaInfo.kCGImageAlphaNone.value)
            CGContextDrawImage(ctx, CGRectMake(0.0, 0.0, w.toDouble(), h.toDouble()), image)
            CGContextRelease(ctx)
            CGColorSpaceRelease(gray)
        }
        out
    }

    actual fun stamp(jpeg: ByteArray, text: String): ByteArray = autoreleasepool {
        val image = decode(jpeg) ?: return@autoreleasepool jpeg
        val (w, h) = image.size.useContents { width to height }
        val font = maxOf(h / 24, 10.0)
        UIGraphicsBeginImageContextWithOptions(image.size, true, 1.0)
        image.drawInRect(CGRectMake(0.0, 0.0, w, h))
        NSString.create(string = " $text ").drawAtPoint(
            CGPointMake(0.0, h - font * 1.4),
            withAttributes = mapOf<Any?, Any?>(
                NSFontAttributeName to UIFont.monospacedDigitSystemFontOfSize(font, 0.0),
                NSForegroundColorAttributeName to UIColor.whiteColor,
                NSBackgroundColorAttributeName to UIColor.blackColor.colorWithAlphaComponent(0.55),
            ),
        )
        val drawn = UIGraphicsGetImageFromCurrentImageContext()
        UIGraphicsEndImageContext()
        val data = drawn?.let { UIImageJPEGRepresentation(it, 0.85) } ?: return@autoreleasepool jpeg
        ByteArray(data.length.toInt()).also { out -> if (out.isNotEmpty()) out.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) } }
    }
}
