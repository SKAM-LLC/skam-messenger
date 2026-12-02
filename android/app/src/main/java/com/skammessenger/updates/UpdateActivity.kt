package com.skammessenger.updates

import com.skammessenger.R
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.*

/** Only launches Android's installer for an authenticated APK of this installed package. */
class UpdateActivity:Activity() {
    private val engine get()=UpdateEngine.get(this)
    private lateinit var title:TextView
    private lateinit var detail:TextView
    private lateinit var progress:ProgressBar
    private lateinit var action:Button
    private var permissionOpened=false
    private var permissionDialog=false
    private val listener:(UpdateState)->Unit={render(it)}
    override fun onCreate(saved:Bundle?){
        super.onCreate(saved);backCallback()
        permissionOpened=saved?.getBoolean("permissionOpened",false) ?: false
        permissionDialog=saved?.getBoolean("permissionDialog",false) ?: false
        // Under the theme's see-through bars, the window's own ground (Play Console 2026-11-17, edge to edge).
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.rgb(10,10,11)))
        val root=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(28),dp(32),dp(28),dp(32));setBackgroundColor(Color.rgb(10,10,11))}
        title=TextView(this).apply {textSize=24f;setTextColor(Color.WHITE);text=getString(R.string.up_skam_update)};root.addView(title)
        detail=TextView(this).apply {textSize=16f;setTextColor(Color.rgb(190,190,198));setPadding(0,dp(20),0,dp(20))};root.addView(detail)
        progress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {max=100;progressTintList=android.content.res.ColorStateList.valueOf(Color.rgb(151,199,177))};root.addView(progress,LinearLayout.LayoutParams(-1,dp(8)))
        action=Button(this).apply {text=getString(R.string.up_cancel);isAllCaps=false;setOnClickListener {engine.cancel();finish()}};root.addView(action,LinearLayout.LayoutParams(-1,dp(52)).apply {topMargin=dp(28)})
        setContentView(root);engine.subscribe(listener)
        if(!engine.installerResult(this,intent))engine.begin()
    }
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
    override fun onSaveInstanceState(out:Bundle){super.onSaveInstanceState(out);out.putBoolean("permissionOpened",permissionOpened);out.putBoolean("permissionDialog",permissionDialog)}
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);setIntent(intent);engine.installerResult(this,intent)}
    override fun onResume(){super.onResume();if(permissionOpened){permissionOpened=false;if(engine.canInstall())engine.begin() else render(engine.state.copy(error=UpdateProblem.PERMISSION))}}
    private fun render(s:UpdateState){
        if(isFinishing)return
        title.text=s.update?.let {"SKAM ${it.versionName}"} ?: getString(R.string.up_skam_update)
        progress.isIndeterminate=s.phase!="downloading";progress.visibility=if(s.phase in setOf("error","permission","current","confirmation"))android.view.View.GONE else android.view.View.VISIBLE
        if(s.update!=null && s.phase=="downloading")progress.progress=(100*s.downloaded/s.update.size).toInt()
        detail.text=when(s.phase){
            "downloading"->getString(R.string.up_downloading_of_mb,(s.downloaded/1048576),((s.update?.size?:0)/1048576))
            "verifying"->getString(R.string.up_checking_the_update_s)
            "ready"->getString(R.string.up_getting_the_installation_ready)
            "installing","confirmation"->getString(R.string.up_confirm_the_update_in)
            "permission"->getString(R.string.up_allow_skam_to_install)
            "error"->when(s.error){UpdateProblem.SPACE->getString(R.string.up_not_enough_space_free);UpdateProblem.NETWORK->getString(R.string.up_couldn_t_download_the);UpdateProblem.CANCELLED->getString(R.string.up_download_cancelled);UpdateProblem.INSTALL->getString(R.string.up_the_update_wasn_t);else->getString(R.string.up_couldn_t_check_for)}
            "current"->getString(R.string.up_the_latest_version_is)
            else->getString(R.string.up_getting_the_update_ready)
        }
        action.text=if(s.phase=="permission")getString(R.string.up_open_settings) else if(s.phase in setOf("installing","confirmation"))getString(R.string.up_close) else getString(R.string.up_cancel)
        action.setOnClickListener {if(s.phase=="permission")openPermission() else {if(s.phase !in setOf("installing","confirmation"))engine.cancel();finish()}}
        if(s.phase=="available")engine.begin()
        if(s.phase=="ready") {
            if(engine.canInstall())engine.stage()
            else {engine.needPermission();if(!permissionDialog){permissionDialog=true;AlertDialog.Builder(this).setTitle(getString(R.string.up_android_permission)).setMessage(getString(R.string.up_to_install_the_new)).setPositiveButton(getString(R.string.up_open_settings)){_,_->openPermission()}.setNegativeButton(getString(R.string.up_later)){_,_->engine.cancel();finish()}.show()}}
        }
    }
    private fun openPermission(){if(android.os.Build.VERSION.SDK_INT<26){engine.begin();return};permissionOpened=true;startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,android.net.Uri.parse("package:$packageName")))}
    @Deprecated("Deprecated in Java") override fun onBackPressed(){if(engine.state.phase !in setOf("installing","confirmation"))engine.cancel();super.onBackPressed()}
    // From Android 13 onBackPressed is no longer called - the same through the callback.
    private fun backCallback(){if(android.os.Build.VERSION.SDK_INT>=33)onBackInvokedDispatcher.registerOnBackInvokedCallback(
        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT){if(engine.state.phase !in setOf("installing","confirmation"))engine.cancel();finish()}}
    override fun onDestroy(){engine.unsubscribe(listener);super.onDestroy()}
}
