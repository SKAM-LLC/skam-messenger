package com.skammessenger.wallet

import android.app.Activity
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** Reapply insets to each replacement root, including IME and display cutouts. */
internal object WalletInsets {
    fun install(activity:Activity,root:View){
        WindowCompat.setDecorFitsSystemWindows(activity.window,false)
        root.fitsSystemWindows=false
        ViewCompat.setOnApplyWindowInsetsListener(root){view,insets->
            val bars=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard=insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left,bars.top,bars.right,maxOf(bars.bottom,keyboard.bottom))
            insets
        }
        root.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View){ViewCompat.requestApplyInsets(v)}
            override fun onViewDetachedFromWindow(v:View){}
        })
        ViewCompat.requestApplyInsets(root)
    }
}
