package com.camhub.app.model

/** Cameras that answer right now. */
fun List<SmartDevice>.onlineCameraCount(): Int = count { it.isOnline }
