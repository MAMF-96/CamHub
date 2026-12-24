package com.camhub.app.media

import com.camhub.app.model.PictureLook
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
import platform.CoreGraphics.CGContextRestoreGState
import platform.CoreGraphics.CGContextRotateCTM
import platform.CoreGraphics.CGContextSaveGState
import platform.CoreGraphics.CGContextScaleCTM
import platform.CoreGraphics.CGContextTranslateCTM
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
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
import platform.UIKit.UIGraphicsGetCurrentContext
import platform.UIKit.UIGraphicsGetImageFromCurrentImageContext
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.drawAtPoint
import platform.posix.memcpy
import kotlin.math.PI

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

    actual fun draw(jpeg: ByteArray, text: String?, look: PictureLook): ByteArray = autoreleasepool {
        val image = decode(jpeg) ?: return@autoreleasepool jpeg
        val (w, h) = image.size.useContents { if (look.sideways) height to width else width to height }
        val font = maxOf(h / 24, 10.0)
        UIGraphicsBeginImageContextWithOptions(CGSizeMake(w, h), true, 1.0)
        val ctx = UIGraphicsGetCurrentContext()
        CGContextSaveGState(ctx)
        // The last one called is applied to the picture first: turned, then mirrored, then moved to the middle.
        CGContextTranslateCTM(ctx, w / 2, h / 2)
        if (look.mirror) CGContextScaleCTM(ctx, -1.0, 1.0)
        CGContextRotateCTM(ctx, look.turn * PI / 180)
        val (iw, ih) = if (look.sideways) h to w else w to h
        image.drawInRect(CGRectMake(-iw / 2, -ih / 2, iw, ih))
        CGContextRestoreGState(ctx)
        if (text != null) NSString.create(string = " $text ").drawAtPoint(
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
