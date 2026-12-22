package de.streamhub.tv

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.*
import java.util.concurrent.Executors

class PlexSettingsActivity : Activity() {
    private val store by lazy { PlexStore(this) }
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var panel: LinearLayout
    private fun dp(n:Int) = (resources.displayMetrics.density*n+0.5f).toInt()
    override fun onCreate(savedInstanceState:Bundle?) { super.onCreate(savedInstanceState); render() }
    private fun message(s:String) { if(!isFinishing && !isDestroyed) AlertDialog.Builder(this).setMessage(s).setPositiveButton("OK",null).show() }
    private fun button(s:String, action:()->Unit) {
        panel.addView(Ui.button(this,s,false,action),Ui.lp(-1,dp(49)).apply{bottomMargin=dp(8)})
    }
    private fun render() {
        val scroll=ScrollView(this)
        panel=Ui.vertical(this).apply{setPadding(dp(26),dp(20),dp(26),dp(20));setBackgroundColor(Ui.BG)}
        scroll.addView(panel);setContentView(scroll)
        panel.addView(Ui.text(this,"Private Plex-Server",26f,Ui.TEXT,true))
        panel.addView(Ui.text(this,"Eigene autorisierte Server · HTTPS mit gültigem Zertifikat · Direct Play",15f,Ui.SOFT))
        val profiles=runCatching{store.profiles()}.getOrElse{message("Profilspeicher nicht lesbar. Keine Daten verändert.");return}
        button("Server hinzufügen"){edit(null)}
        profiles.forEach { p ->
            panel.addView(Ui.text(this,p.name+" · "+if(p.enabled)"Aktiv" else "Inaktiv",20f,Ui.TEXT,true))
            button("Verbindung testen"){test(p)}
            button("Bearbeiten"){edit(p)}
            button(if(p.enabled)"Deaktivieren" else "Aktivieren"){change{store.toggle(p.id)}}
            button("Entfernen"){AlertDialog.Builder(this).setMessage(p.name+" entfernen?").setNegativeButton("Abbrechen",null)
                .setPositiveButton("Entfernen"){_,_->change{store.delete(p.id)}}.show()}
        }
        panel.getChildAt(2)?.requestFocus()
    }
    private fun change(action:()->Unit){runCatching{action()}.fold({render()},{message("Änderung konnte nicht gespeichert werden.")})}
    private fun edit(old:PlexProfile?) {
        val box=Ui.vertical(this).apply{setPadding(dp(22),dp(8),dp(22),dp(8))}
        fun field(h:String,v:String,secret:Boolean=false):EditText {
            val f=EditText(this).apply{hint=h;setSingleLine(true);inputType=if(secret)InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT;setText(v)}
            box.addView(f,Ui.lp(-1,-2));return f
        }
        val name=field("Servername",old?.name.orEmpty())
        val origin=field("https://server:32400",old?.origin.orEmpty())
        val token=field(if(old==null)"Plex-Zugriffstoken" else "Token (leer = unverändert)","",true)
        val d=AlertDialog.Builder(this).setTitle("Plex-Profil").setView(box).setNegativeButton("Abbrechen",null).setPositiveButton("Speichern",null).create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val r=runCatching{store.upsert(old,name.text.toString(),origin.text.toString(),token.text.toString())}
            if(r.isSuccess){d.dismiss();render()}else token.error="Name, HTTPS-Adresse und autorisierten Token prüfen."
        }
    }
    private fun test(p:PlexProfile){
        Toast.makeText(this,"Verbindung wird geprüft …",Toast.LENGTH_SHORT).show()
        worker.execute{val r=runCatching{PlexClient(p).catalog()};runOnUiThread{
            if(r.isSuccess){val result=r.getOrThrow();message("Server erreichbar. "+result.first.size+" Titel geladen. Wiedergabe noch nicht geprüft.")}
            else message("Verbindung fehlgeschlagen. HTTPS-Adresse, Zertifikat, Token und Netzwerk prüfen.")
        }}
    }
    override fun onDestroy(){worker.shutdownNow();super.onDestroy()}
}
