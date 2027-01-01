package com.zeroclear.app

import android.app.Application

class ZeroClearApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ZeroClearStore.init(this)
    }
}
