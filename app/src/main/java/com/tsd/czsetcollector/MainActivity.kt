package com.tsd.czsetcollector

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.InputMethodManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import android.text.method.ScrollingMovementMethod
import android.util.Base64
import android.util.AtomicFile
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.gson.Gson
import com.tsd.czsetcollector.databinding.ActivityMainBinding
import kotlinx.coroutines.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity:AppCompatActivity() {
    private lateinit var b:ActivityMainBinding
    private lateinit var prefs:SharedPreferences
    private lateinit var store:QueueStore
    private lateinit var profileStore:ProfileStore
    private val gson=Gson()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
    private val mainHandler=Handler(Looper.getMainLooper())
    private var snapshot=Snapshot()
    private val profiles=mutableListOf<OrganizationProfile>()
    private var selected=0
    private var halted=false
    private var networkBusy=false
    private var readingPcStatuses = false
    private var pendingPcTransfer: Pair<OrganizationProfile, PcConfig>? = null
    private var catalogBusy = false
    private var catalogDraft: CatalogEntry? = null
    private var catalogSent: Pair<PcConfig, List<CatalogEntry>>? = null
    private var catalogRetryAt = 0L
    private var catalogRefreshAt = 0L
    private val catalogFile by lazy { CatalogFile(File(noBackupFilesDir, "shared-catalog.json")) }
    private var catalogReplica: CatalogSnapshot? = null
    private var catalogFileLoaded = false
    private var catalogDownloading = false
    private var catalogPollAt = 0L
    private var catalogDownloadError: String? = null
    private var catalogSearchDialog: AlertDialog? = null
    private var catalogCameraStarting = false
    private val catalogDevice by lazy {
        prefs.getString("shared_catalog_device", null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString("shared_catalog_device", it).commit()
        }
    }
    private val catalogLabel get() = "${Build.MODEL.take(80)} · ${catalogDevice.take(6)}"
    private var updateBusy = false
    private var pendingUpdate: VerifiedUpdate? = null
    private val statusReads=StatusReadRotation()
    private var maintenance=false
    private var pairMode=false
    private var pc=PcConfig()
    private var checkingPcConnection = false
    private var pcConnectionFeedback: String? = null
    private var foreground=false
    private val work=WorkSession()
    private var dialogDepth=0
    private var editorOpen=false
    private var profileActionsOpen=false
    private var editingIndex:Int?=null
    private var editorScanTarget:GtinInput?=null
    private var profileCameraTarget: Pair<GtinInput, String>? = null
    private val scanEcho=ScanEchoGuard()
    private var scanFeedback:ScanFeedback?=null
    private var scanResult=""
    private var scanResultError=false
    private var lastScanSignal:ScanSignal?=null
    private val workScreen=WorkScreenFeedback()
    private val endDuplicateFlash=Runnable{workScreen.clearFlash();render()}
    private var queueView=QueueView.CURRENT
    private var historySession:String?=null
    private var historyOptions=emptyList<SessionOption>()
    private var keyboardSuppressed=false
    private var activeToast:Toast?=null
    private var cameraDialog: CameraScanDialog? = null
    private var restoredCameraState: Bundle? = null
    private var boxScanDialog: AlertDialog? = null
    private var boxReader: ((String) -> Unit)? = null
    private var boxCameraAction: ((List<String>) -> (() -> Unit))? = null
    private var relabelSending = false
    private var relabelRetryAt = 0L
    private var relabelDeliveryNote: String? = null
    private val relabelIssues = mutableMapOf<DeferredBoxRelabel, String>()
    private var markingDialog: AlertDialog? = null
    private var markingReader: ((String) -> Unit)? = null
    private var markingTransfer = false
    private val markingFile by lazy { AtomicFile(File(noBackupFilesDir, "marking-draft.json")) }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openPhoneCamera()
        else toast("Разрешите доступ к камере в настройках Android.")
    }
    private val catalogCameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) b.root.post { openCatalogCamera() }
        else toast("Разрешите доступ к камере в настройках Android.")
    }
    private val pairingCameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) b.root.post { openPairingCamera() }
        else toast("Разрешите доступ к камере для QR помощника.")
    }
    private val boxCameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = boxCameraAction
        boxCameraAction = null
        if (granted) action?.let { b.root.post { openBoxCamera(it) } }
        else toast("Разрешите доступ к камере в настройках Android.")
    }
    private val profileCameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) b.root.post { openProfileCamera() }
        else {
            profileCameraTarget = null
            toast("Разрешите доступ к камере в настройках Android.")
        }
    }
    private val updateSourceSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val update = pendingUpdate
        pendingUpdate = null
        if (update != null) b.root.post {
            if (canInstallFromApp()) attempt { installVerifiedUpdate(update) }
            else {
                update.file.delete()
                toast("Android ещё не разрешил установку из приложения.")
            }
        }
    }
    private val saveProfilesToDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) attempt {
            check(work.profile == null && !editorOpen && !halted) { "Сначала закройте редактор и выйдите к профилям." }
            val data = readStoredProfiles()
            val encoded = ProfileBackup.encode(data)
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val output = contentResolver.openOutputStream(uri, "wt")
                            ?: error("Хранилище не открыло файл для записи.")
                        output.use { it.write(encoded.toByteArray(Charsets.UTF_8)) }
                        require(ProfileBackup.decode(readBackup(uri)) == data) { "Не удалось проверить сохранённую копию профилей." }
                    }
                    toast("Копия профилей сохранена и проверена.")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { toast(e.message ?: "Не удалось сохранить копию профилей.") }
            }
        }
    }
    private val receiveBluetoothFile=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null)attempt{
            check(canReceiveBluetoothFile()){"Сначала завершите рабочую сессию и закройте редактор"}
            val transfer=BluetoothTransfers.decode(readBackup(uri))
            BluetoothTransfers.receive(snapshot,transfer,System.currentTimeMillis())
            val job=transfer.job
            val message=if(job==null)"Будет добавлен профиль «${transfer.profile.title}»."
                else "Будут добавлены профиль «${transfer.profile.title}» и готовый набор из ${job.children.size} пачек. Для подписи отправьте его с одного ТСД."
            guardDialog().setTitle("Принять с другого ТСД?").setMessage(message)
                .setNegativeButton("Отмена",null).setPositiveButton("Принять"){_,_->attempt{
                    check(canReceiveBluetoothFile()){"Сначала завершите рабочую сессию и закройте редактор"}
                    val next=BluetoothTransfers.receive(snapshot,transfer,System.currentTimeMillis())
                    val profileFile=ProfileBackup.encode(ProfileData(listOf(transfer.profile),0))
                    val merged=profileStore.repository.importBackup(profileFile)
                    if(next!==snapshot && persist(next))snapshot=next
                    profiles.clear();profiles.addAll(merged.data.profiles);selected=merged.data.selectedIndex
                    profileSpinner();render()
                    if(!halted)toast(if(job==null)"Профиль принят" else "Набор принят и сохранён в очереди ТСД")
                }}.show()
        }
    }
    private val importProfiles=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null)attempt{
            check(work.profile==null && !halted){"Сначала выйдите к выбору профиля"}
            val raw=readBackup(uri);val incoming=ProfileBackup.decode(raw)
            require(incoming.profiles.isNotEmpty()){"В резервной копии нет профилей"}
            val preview=ProfileBackup.merge(ProfileData(profiles.toList(),selected),incoming)
            guardDialog().setTitle("Импорт профилей")
                .setMessage("В файле: ${incoming.profiles.size}. Добавить: ${preview.added}, уже есть: ${preview.unchanged}, переименовать: ${preview.renamed}.\nСуществующие шаблоны сохранятся. Очередь и подключение к ПК не меняются.")
                .setNegativeButton("Отмена",null).setPositiveButton("Импортировать"){_,_->attempt{
                    check(work.profile==null && !halted){"Сначала выйдите к выбору профиля"}
                    val merged=profileStore.repository.importBackup(raw)
                    profiles.clear();profiles.addAll(merged.data.profiles);selected=merged.data.selectedIndex
                    profileSpinner();render();log("Импорт профилей проверен: добавлено ${merged.added}; очередь сохранена")
                    toast("Профили импортированы и проверены. Проверьте ИНН и состав перед работой.")
                }}.show()
        }
    }
    private val importQueue=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null)attempt{
            check(work.profile==null && !halted){"Сначала выйдите к выбору профиля"}
            val raw=readBackup(uri);val incoming=QueueBackup.prepareImport(readStoredQueue(),raw)
            guardDialog().setTitle("Перенести очередь 1.3.0?")
                .setMessage("Готовых наборов: ${incoming.jobs.size}; незавершённый: ${if(incoming.current!=null)"есть" else "нет"}.\nИдентификаторы, статусы и отметки отправки сохранятся. Перенос возможен только в пустую очередь. Старую программу не удаляйте; продолжайте работу в одной выбранной версии.")
                .setNegativeButton("Отмена",null).setPositiveButton("Перенести"){_,_->attempt{
                    check(work.profile==null && !halted){"Сначала выйдите к выбору профиля"}
                    try {snapshot=store.importEmpty(raw)}catch(e:Exception){storageFailure(e);return@attempt}
                    restoreWork();render()
                    log("Перенос очереди проверен. Статусы, идентификаторы и отметки отправки сохранены.")
                    toast("Очередь перенесена и проверена. Поток на паузе.")
                }}.show()
        }
    }
    private val restartScan:Runnable=Runnable {
        if(canFlow()) {
            startSoftwareScanTrigger()
            mainHandler.postDelayed(scanPulse,6500)
        }
    }
    private val scanPulse:Runnable=Runnable {
        if(canFlow()) {
            stopSoftwareScanTrigger()
            mainHandler.postDelayed(restartScan,80)
        }
    }
    private val keyboardScan=Runnable {
        if(!canReceive() || pairMode)return@Runnable
        val raw=b.etScanInput.text.toString()
        if(raw.isNotBlank() && runCatching{Codes.normalize(raw)}.isSuccess)consumeKeyboardScan()
    }
    private val logFile:File get()=File(getExternalFilesDir(null),"tsd_cz_logs.txt")
    private val poll=object:Runnable {override fun run(){if(foreground){sync(false,false);publishCatalog();refreshCatalogReplica();sendDeferredRelabels();mainHandler.postDelayed(this,10000)}}}
    private val receiver=object:BroadcastReceiver() {
        override fun onReceive(context:Context?,intent:Intent?) {
            if(intent==null)return
            val raw=intent.getStringExtra("m3scannerdata")?:intent.getStringExtra("scannerdata")
                ?:intent.getStringExtra("barcode_string")?:intent.getStringExtra("data")
                ?:intent.getStringExtra("scan_data")?:intent.getStringExtra("extra_barcode_data")
                ?:intent.getByteArrayExtra("barcode")?.let{String(it,Charsets.UTF_8)}
            if(!raw.isNullOrBlank())scan(raw)
        }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState);b=ActivityMainBinding.inflate(layoutInflater);setContentView(b.root)
        restoredCameraState = savedInstanceState?.getBundle("camera_dialog")
        profileActionsOpen = savedInstanceState?.getBoolean("profile_actions_open") ?: false
        ViewCompat.setOnApplyWindowInsetsListener(b.root){view,insets->
            if(insets.isVisible(WindowInsetsCompat.Type.ime()) && workKeyboardCanHide()){
                view.post{hideWorkKeyboard()}
            }
            insets
        }
        maintenance=intent?.getBooleanExtra("chz_maintenance",false)==true
        prefs=getSharedPreferences("cz_multi_profiles",Context.MODE_PRIVATE);store=QueueStore(filesDir);profileStore=ProfileStore(prefs,filesDir)
        scanFeedback=ScanFeedback(this,prefs.getBoolean("scan_sound",true),prefs.getBoolean("scan_voice",true),savedScanVoice())
        b.tvLog.movementMethod=ScrollingMovementMethod()
        b.tvAppVersion.text="${BuildConfig.VERSION_NAME} · Профиль → Сборка · Поток"
        try {snapshot=store.load()} catch(e:Exception){storageFailure(e)}
        try {pc=gson.fromJson(prefs.getString("pc_connection",null),PcConfig::class.java)?:PcConfig()}catch(e:Exception){pc=PcConfig()}
        b.spinnerEnvironment.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,
            listOf("PRODUCTION — реальный ЧЗ","SANDBOX — тестовый контур"))
        b.spinnerQueueView.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,QueueView.values().map{it.label})
        loadProfiles();listeners();restoreWork();render()
        onBackPressedDispatcher.addCallback(this,object:OnBackPressedCallback(true){
            override fun handleOnBackPressed(){
                when {
                    pairMode -> {pairMode=false;pauseFlow();render()}
                    work.profile!=null -> requestProfilePage()
                    editorOpen -> closeProfileEditor()
                    profileActionsOpen -> { profileActionsOpen = false; render() }
                    else -> {isEnabled=false;onBackPressedDispatcher.onBackPressed();isEnabled=true}
                }
            }
        })
        log("Запуск ${BuildConfig.VERSION_NAME}. Профиль зафиксирован при входе в сборку. Подпись только на ПК.")
        handleStagedMigration(intent)
        handleBackupRequest(intent)
    }
    override fun onNewIntent(intent:Intent?) {
        super.onNewIntent(intent)
        if(intent!=null){
            setIntent(intent)
            if(intent.hasExtra("chz_maintenance")){maintenance=intent.getBooleanExtra("chz_maintenance",false);pauseFlow();render()}
            handleStagedMigration(intent);handleBackupRequest(intent)
        }
    }
    override fun onResume(){
        super.onResume();foreground=true
        scanFeedback?.resume()
        restoredCameraState?.let { state ->
            restoredCameraState = null
            openPhoneCamera(state)
        }
        val f=IntentFilter().apply {
            addAction("com.android.server.scannerservice.broadcast");addAction("com.m3.scan.action.SCANNER_OUTPUT")
            addAction("android.intent.ACTION_DECODE_DATA");addAction("com.scan.output");addAction("com.tsd.czsetcollector.SCAN_ACTION")
        }
        if(Build.VERSION.SDK_INT>=33)registerReceiver(receiver,f,Context.RECEIVER_EXPORTED) else registerReceiver(receiver,f)
        mainHandler.postDelayed(poll,10000)
    }
    override fun onPause(){
        boxScanDialog?.dismiss()
        markingDialog?.dismiss()
        workScreen.clearFlash();mainHandler.removeCallbacks(endDuplicateFlash)
        foreground=false;mainHandler.removeCallbacks(poll);pairMode=false;pauseFlow();clearScanInput()
        scanFeedback?.pause()
        try{unregisterReceiver(receiver)}catch(e:Exception){};super.onPause()
    }
    override fun onWindowFocusChanged(hasFocus:Boolean){
        super.onWindowFocusChanged(hasFocus)
        if(!::b.isInitialized)return
        if(hasFocus)b.root.post{hideWorkKeyboard()}
        else if(work.streaming)pauseFlow()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        cameraDialog?.takeUnless { it.temporaryMode }?.let { outState.putBundle("camera_dialog", it.saveState()) }
        outState.putBoolean("profile_actions_open", profileActionsOpen)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy(){cameraDialog?.dismiss();scanFeedback?.pause();scope.cancel();mainHandler.removeCallbacksAndMessages(null);super.onDestroy()}
    private fun listeners(){
        b.btnResumeAfterUpdate.setOnClickListener{maintenance=false;render()}
        b.btnFeedbackSettings.setOnClickListener{feedbackSettings()}
        b.btnViewQueue.setOnClickListener{showQueueViewer()}
        b.btnRemoveSet.setOnClickListener { openDeleteScan() }
        b.btnRemoveSetFromProfiles.setOnClickListener { openDeleteScan() }
        b.btnReplaceBox.setOnClickListener { openBoxReplacement() }
        b.btnReplaceBoxFromProfiles.setOnClickListener { openBoxReplacement() }
        b.btnDeferredRelabels.setOnClickListener { openDeferredRelabels() }
        b.btnDeferredRelabelsFromProfiles.setOnClickListener { openDeferredRelabels() }
        b.btnRefreshFromProfiles.setOnClickListener{sync(false,true)}
        b.btnBeginSession.setOnClickListener{attempt{
            check(!maintenance && !halted){"Сначала завершите проверку обновления"}
            val p=checkNotNull(work.profile){"Сначала выберите рабочий профиль"}
            if(beginTrackedSession(p)){clearScanInput();render();log("Новая сессия начата. Старые наборы остались в истории.")}
        }}
        b.spinnerQueueView.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{
            override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long){
                val next=QueueView.values().getOrNull(position) ?: return
                if(next!=queueView){queueView=next;render()}
            }
            override fun onNothingSelected(parent:AdapterView<*>?){}
        }
        b.spinnerSessionHistory.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{
            override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long){
                val next=historyOptions.getOrNull(position)?.id ?: return
                if(next!=historySession){historySession=next;render()}
            }
            override fun onNothingSelected(parent:AdapterView<*>?){}
        }
        b.spinnerProfiles.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{
            override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long){
                if(work.profile!=null || halted || editorOpen || position !in profiles.indices)return
                selected=position;prefs.edit().putInt("selected_profile_index",position).apply();applyProfile(profiles[position]);render()
            }
            override fun onNothingSelected(parent:AdapterView<*>?){}
        }
        b.btnSaveProfile.setOnClickListener {attempt{
            check(work.profile==null && snapshot.current==null){"Профиль заблокирован на время работы"}
            saveProfile(inputProfile());closeProfileEditor();log("Профиль и состав сохранены")
        }}
        b.btnProfileActions.setOnClickListener { profileActionsOpen = !profileActionsOpen; render() }
        b.btnEditProfile.setOnClickListener { openProfileEditor(profiles[selected],selected) }
        b.btnCloseProfileEditor.setOnClickListener { closeProfileEditor() }
        b.btnNewProfile.setOnClickListener {
            if(work.profile!=null || snapshot.current!=null || halted)return@setOnClickListener
            val base=profiles[selected]
            openProfileEditor(OrganizationProfile(inn=base.inn,environment=base.environment,
                title=ProfileEditing.availableTitle("Новый профиль",profiles)),null)
        }
        b.btnDuplicateProfile.setOnClickListener {
            if(work.profile!=null || snapshot.current!=null || halted)return@setOnClickListener
            val base=profiles[selected]
            openProfileEditor(base.copy(title=ProfileEditing.availableTitle(base.title+" (копия)",profiles),
                template=base.template.copy(expected=base.template.expected.toMap())),null)
        }
        b.etSetGtin.setOnFocusChangeListener{_,focused->if(focused && editorOpen)selectEditorTarget(b.etSetGtin,"GTIN набора")}
        b.btnScanSetGtin.setOnClickListener{startEditorScan(b.etSetGtin,"GTIN набора")}
        b.btnCameraSetGtin.visibility = if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) View.VISIBLE else View.GONE
        b.btnCameraSetGtin.setOnClickListener { requestProfileCamera(b.etSetGtin, "GTIN набора") }
        b.compositionEditor.onTarget={field,label->selectEditorTarget(field,label)}
        b.compositionEditor.onScan={field,label->startEditorScan(field,label)}
        b.compositionEditor.onCamera={field,label->requestProfileCamera(field,label)}
        b.compositionEditor.onError={toast(it)}
        b.btnAddCompositionRow.setOnClickListener{attempt{b.compositionEditor.addRow().requestFocus()}}
        b.btnBackupAll.setOnClickListener{showBackupDialog()}
        b.btnStartWork.setOnClickListener {attempt{
            check(!maintenance && !halted){"Сначала завершите проверку обновления"}
            check(snapshot.current==null){"Сначала завершите незавершённый набор"}
            val p=if(editorOpen)inputProfile() else profiles[selected]
            work.enter(p,snapshot.current)
            try {
                if(editorOpen)saveProfile(p)
                if(!beginTrackedSession(checkNotNull(work.profile))){work.leave(null);return@attempt}
            } catch(e:Exception) {work.leave(null);throw e}
            profileActionsOpen=false;editorOpen=false;editingIndex=null;editorScanTarget=null;clearScanInput();hideKeyboard();render()
            scanResult=if(snapshot.current==null)"Готово к сканированию набора." else "Набор открыт. Продолжайте сканировать пачки."
            scanResultError=false;render()
            b.workPage.scrollTo(0,0);b.etScanInput.requestFocus()
            log("Начата работа: ${p.title}. Профиль нельзя переключить внутри сборки.")
        }}
        b.btnBackProfiles.setOnClickListener {requestProfilePage()}
        b.btnFlow.setOnClickListener {if(work.streaming)pauseFlow() else attempt{startFlow()}}
        b.btnCameraScan.visibility = if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) View.VISIBLE else View.GONE
        b.btnCameraScan.setOnClickListener {
            if (canReceive()) openPhoneCamera()
        }
        b.btnDeleteProfile.setOnClickListener {
            if(work.profile!=null || snapshot.current!=null || halted || editorOpen)return@setOnClickListener
            if(profiles.size<=1){toast("Единственный профиль не удаляется");return@setOnClickListener}
            val at=selected
            val target=profiles.getOrNull(at) ?: return@setOnClickListener
            guardDialog(onDismiss={scanFeedback?.stopSpeech()}).setTitle("Удалить профиль «${target.title}»?")
                .setMessage("Будет удалён только профиль «${target.title}» и его шаблон.\nОчередь не удаляется: собранные наборы останутся со своим ИНН и составом.")
                .setNegativeButton("Отмена",null).setPositiveButton("Удалить"){_,_->
                    attempt{
                        check(work.profile==null && snapshot.current==null && !halted && !editorOpen){"Профиль заблокирован на время работы"}
                        check(selected==at && profiles.getOrNull(at)==target){"Выбранный профиль изменился. Повторите удаление."}
                        val next=profiles.toMutableList().apply{removeAt(at)}
                        profileStore.repository.save(ProfileData(next,0))
                        profiles.clear();profiles.addAll(next);selected=0;profileSpinner();closeProfileEditor()
                    }
                }.show()
            scanFeedback?.warnBeforeProfileDeletion()
        }
        b.btnExportProfiles.setOnClickListener{attempt{
            pauseFlow()
            val encoded=ProfileBackup.encode(ProfileData(profiles.toList(),selected))
            val f=File(getExternalFilesDir(null),"chz-profiles-backup.json")
            f.writeText(encoded,Charsets.UTF_8)
            require(ProfileBackup.decode(f.readText(Charsets.UTF_8))==ProfileData(profiles.toList(),selected)){"Не удалось проверить файл экспорта"}
            share(f,"application/json");log("Экспорт всех профилей проверен. Ключ ПК и КЭП исключены.")
        }}
        b.btnImportProfiles.setOnClickListener{pauseFlow();importProfiles.launch(arrayOf("*/*"))}
        b.btnSharedCatalog.setOnClickListener { showCatalogSearch() }
        b.btnMarkingDraft.setOnClickListener { attempt { openMarkingDraft() } }
        b.btnSaveProfilesToCloud.setOnClickListener {
            pauseFlow()
            val date = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.ROOT).format(Date())
            saveProfilesToDocument.launch("chz-profiles-$date.json")
        }
        b.btnImportQueue.setOnClickListener{pauseFlow();importQueue.launch(arrayOf("*/*"))}
        b.btnShareProfileToTsd.setOnClickListener{profiles.getOrNull(selected)?.let(::showBluetoothShare)}
        b.btnShareSetToTsd.setOnClickListener{work.profile?.let(::showBluetoothShare)}
        b.btnReceiveFromTsd.setOnClickListener{if(canReceiveBluetoothFile())receiveBluetoothFile.launch(arrayOf("*/*"))}
        b.btnConnectPc.setOnClickListener{connectDialog()}
        b.btnSendDraft.setOnClickListener{pauseFlow();sync(true,true)}
        b.btnRefresh.setOnClickListener{pauseFlow();sync(false,true)}
        b.btnResetCurrentSet.setOnClickListener{
            val j=snapshot.current?:return@setOnClickListener
            guardDialog(onDismiss={scanFeedback?.stopSpeech()}).setTitle("Сбросить текущий набор?")
                .setMessage("Сканирование этого набора придётся начать заново. Будет удалён код набора и все его отсканированные пачки (${j.children.size}).")
                .setNegativeButton("Оставить набор",null).setPositiveButton("Сбросить набор"){_,_->
                    val next=SessionAccounting.discardCurrent(snapshot)
                    if(persist(next)){snapshot=next;pauseFlow();clearScanInput();showScanResult("Незавершённый набор сброшен. Готово к следующему набору.")}
                }.show()
            scanFeedback?.warnBeforeReset()
        }
        b.btnShareLog.setOnClickListener{share(logFile,"text/plain")}
        b.btnBackup.setOnClickListener{
            guardDialog().setTitle("Экспорт резервной копии")
                .setMessage("Файл содержит коды маркировки и ИНН, но не ключ подключения к ПК. Передавайте только себе.")
                .setNegativeButton("Отмена",null).setPositiveButton("Экспортировать"){_,_->attempt{
                    val encoded=QueueBackup.encode(readStoredQueue())
                    val f=File(getExternalFilesDir(null),"chz-queue-backup.json");f.writeText(encoded,Charsets.UTF_8)
                    require(QueueBackup.decode(f.readText(Charsets.UTF_8))==snapshot){"Не удалось проверить файл очереди"}
                    share(f,"application/json")
                }}.show()
        }
        b.btnCheckUpdate.setOnClickListener { checkAndroidUpdate() }
        b.btnUpdateFromProfiles.setOnClickListener { checkAndroidUpdate() }
        b.etScanInput.showSoftInputOnFocus=false
        b.etScanInput.setOnFocusChangeListener{view,focused->if(focused)view.post{hideWorkKeyboard()}}
        b.etScanInput.setOnEditorActionListener{_,_,_->consumeKeyboardScan();true}
        b.etScanInput.addTextChangedListener(object:TextWatcher{
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){}
            override fun afterTextChanged(s:Editable?){
                if(keyboardSuppressed)return
                mainHandler.removeCallbacks(keyboardScan)
                if(canReceive())mainHandler.postDelayed(keyboardScan,200)
            }
        })
        b.btnScan.setOnClickListener{
            if(!canReceive())return@setOnClickListener
            pauseFlow();clearScanInput();b.etScanInput.requestFocus();hideKeyboard();startSoftwareScanTrigger()
        }
    }
    private fun loadProfiles(){
        try {
            val saved=profileStore.repository.load()
            profiles.addAll(saved.profiles);selected=saved.selectedIndex
        }catch(e:Exception){log("Профили не прочитаны; исходные данные защищены от перезаписи.");storageFailure(e)}
        if(profiles.isEmpty())profiles.add(OrganizationProfile(title="Основной профиль"))
        selected=selected.coerceIn(0,profiles.lastIndex);profileSpinner()
    }
    private fun profileSpinner(){
        b.spinnerProfiles.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,profiles)
        b.spinnerProfiles.setSelection(selected);applyProfile(profiles[selected])
    }
    private fun applyProfile(p:OrganizationProfile){
        if(work.profile!=null)return
        b.etProfileTitle.setText(p.title);b.etInn.setText(p.inn)
        b.spinnerEnvironment.setSelection(if(p.environment=="sandbox")1 else 0)
        val template=p.template
        b.etSetGtin.setText(template.setGtin)
        b.compositionEditor.show(template.expected)
        if(p.pg!="grocery")log("В старом профиле была группа ${p.pg}. В этой версии только grocery; проверьте товары перед сохранением.")
    }
    private fun inputProfile():OrganizationProfile {
        val inn=b.etInn.text.toString().trim();require(Codes.inn(inn)){"Проверьте ИНН и контрольные цифры"}
        val title=b.etProfileTitle.text.toString().trim();require(title.isNotBlank()){"Назовите профиль, например «Кириешки 6 / ИП»"}
        val gtin=b.etSetGtin.validated()
        return OrganizationProfile(inn,"grocery",title,if(b.spinnerEnvironment.selectedItemPosition==1)"sandbox" else "production",
            Template(gtin,b.compositionEditor.composition()))
    }
    private fun scan(raw:String){
        if(halted || maintenance || !foreground || cameraDialog!=null)return
        markingReader?.let { it(raw); return }
        boxReader?.let { it(raw); return }
        if(dialogDepth>0)return
        if(editorOpen && work.profile==null && !pairMode){
            attempt{
                val target=checkNotNull(editorScanTarget){"Нажмите «Скан» рядом с GTIN набора или пачки"}
                require(target.isShown && target.isEnabled){"Выберите поле GTIN для сканирования"}
                target.scan(raw);stopSoftwareScanTrigger();toast("GTIN сохранён; серийный номер исключён")
            };return
        }
        if (pairMode) {
            pairMode = false
            pauseFlow()
            attempt { confirmPcPairing(readPcPairing(raw)) }
            return
        }
        if(Codes.withoutPrefix(raw).startsWith("CZPAIR1:")){toast("Сначала нажмите «Подключить ПК» → «Сканировать QR»");return}
        if(!canReceive())return
        hideWorkKeyboard()
        mainHandler.removeCallbacks(scanPulse);mainHandler.removeCallbacks(restartScan)
        if(work.streaming)stopSoftwareScanTrigger()
        try {
            val profile=checkNotNull(work.profile){"Сначала выберите профиль"}
            val code=Codes.normalize(raw)
            val full=MarkingCode.captured(raw)
            val now=SystemClock.elapsedRealtime()
            if(!scanEcho.accept(code,now)){
                val recent=listOfNotNull(snapshot.current,snapshot.jobs.lastOrNull()).firstOrNull {
                    it.environment==profile.environment && (it.setCode==code || code in it.children)
                }
                if(full!=null && recent!=null && !recent.uploaded && recent.transferStarted!=true &&
                    recent.fullCodes.orEmpty().none { it.startsWith(code) }) {
                    CollectionScan.accept(snapshot,profile,code,full){persist(it)}?.let { snapshot=it.snapshot }
                }
                return
            }
            if (checkFirstBoxProfile(listOf(code), camera = false)) return
            if (SessionAccounting.awaitingFirstBox(snapshot) &&
                code.substring(2, 16) != profile.template.setGtin &&
                code.substring(2, 16) !in profile.template.expected) {
                throw IllegalArgumentException("GTIN коробки не совпадает с профилем «${profile.title}». Проверьте выбранный профиль.")
            }
            val result=CollectionScan.accept(snapshot,profile,code,full){next->persist(next)}
            if(result==null){showScanResult("Код не принят: ошибка сохранения.",true);return}
            snapshot=result.snapshot
            if(result.signal==ScanSignal.COMPLETED)workScreen.savedCompletion(snapshot)
            if(result.signal==ScanSignal.DUPLICATE){
                mainHandler.removeCallbacks(endDuplicateFlash)
                workScreen.duplicate(SystemClock.elapsedRealtime())
                mainHandler.postDelayed(endDuplicateFlash,WorkScreenFeedback.FLASH_MS)
            }
            if(!SessionAccounting.ready(snapshot))pauseFlow()
            showScanResult(result.message,result.signal==ScanSignal.DUPLICATE,result.signal)
            result.signal?.let{signal->
                scanFeedback?.play(signal)
                log(result.message)
            }
        } catch(e:Exception) {
            showScanResult("Код не принят: ${e.message?:"Ошибка"}",true)
            toast(e.message?:"Ошибка");log(e.message?:"Ошибка")
        } finally {scheduleScan(220)}
    }
    private fun beginTrackedSession(profile:OrganizationProfile):Boolean {
        val next=SessionAccounting.begin(snapshot,profile,System.currentTimeMillis())
        if(!persist(next))return false
        snapshot=next
        workScreen.newSession();mainHandler.removeCallbacks(endDuplicateFlash);lastScanSignal=null
        // The ledger contains the frozen profile and is the authoritative restart record.
        if(!prefs.edit().putString("work_session_profile",gson.toJson(profile)).commit())log("Профиль сессии сохранён с очередью; отдельный кэш профиля не записан.")
        queueView=QueueView.CURRENT;b.spinnerQueueView.setSelection(queueView.ordinal)
        historySession=SessionAccounting.active(snapshot)?.id
        scanResult="Новая сессия начата. Сканируйте код набора.";scanResultError=false
        return true
    }
    private fun showScanResult(message:String,error:Boolean=false,signal:ScanSignal?=null){scanResult=message;scanResultError=error;lastScanSignal=signal;render()}

    private fun canScanBoxCodes() = !halted && !maintenance && !editorOpen && !pairMode &&
        dialogDepth == 0 && cameraDialog == null
    private fun canManageBoxCodes() = canScanBoxCodes() && !networkBusy
    private fun canRemoveSets() = canManageBoxCodes() && snapshot.jobs.isNotEmpty()
    private fun deferredRelabels() = snapshot.deferredRelabels.orEmpty()

    private fun saveMarkingDraft(draft: MarkingDraft) {
        val stream = markingFile.startWrite()
        try {
            stream.write(gson.toJson(draft).toByteArray(Charsets.UTF_8))
            markingFile.finishWrite(stream)
        } catch (error: Exception) {
            markingFile.failWrite(stream)
            throw error
        }
        check(markingFile.readFully().toString(Charsets.UTF_8) == gson.toJson(draft)) {
            "Не удалось подтвердить запись черновика."
        }
    }

    private fun clearMarkingDraft() {
        markingFile.delete()
        check(!markingFile.baseFile.exists()) { "Не удалось удалить черновик с ТСД." }
    }

    private fun openMarkingDraft() {
        if (!foreground || halted || maintenance || dialogDepth > 0 || markingTransfer || editorOpen) return
        val saved = try {
            gson.fromJson(markingFile.readFully().toString(Charsets.UTF_8), MarkingDraft::class.java)
        } catch (error: java.io.FileNotFoundException) {
            if (markingFile.baseFile.exists()) throw error
            null
        }
        val profile = profiles.getOrNull(selected)
        val initialBatch = saved?.batch ?: run {
            require(profile != null && Codes.inn(profile.inn)) { "Выберите профиль с действительным ИНН." }
            MarkingBatch(profile.inn, profile.environment)
        }
        var draft = saved ?: MarkingDraft(initialBatch)
        var confirmation: AlertDialog? = null
        val status = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val input = EditText(this).apply {
            hint = "Считайте Data Matrix сканером ТСД"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            showSoftInputOnFocus = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(status)
            addView(input)
        }
        lateinit var dialog: AlertDialog
        fun update(message: String = "") {
            val batch = draft.batch
            val contour = if (batch.environment == "production") "Реальный контур" else "Песочница"
            val pending = if (draft.pendingPcPin != null) "\nЧерновик готов к повторной передаче на тот же ПК." else ""
            status.text = "ИНН ${batch.inn} · $contour\nСохранено полных кодов: ${batch.codes.size}$pending\n$message"
            input.isEnabled = !markingTransfer && draft.pendingPcPin == null
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = batch.codes.isNotEmpty() && !markingTransfer
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = batch.codes.isNotEmpty() && !markingTransfer
            if (input.isEnabled) input.requestFocus()
        }
        markingReader = reader@{ raw ->
            if (markingTransfer || confirmation?.isShowing == true || raw.isBlank()) return@reader
            input.text.clear()
            try {
                val next = draft.append(raw)
                if (next == draft) {
                    update("Код уже сохранён.")
                } else {
                    saveMarkingDraft(next)
                    draft = next
                    update("Полный код сохранён.")
                }
            } catch (error: Exception) {
                update(if (error is IllegalArgumentException || error is IllegalStateException)
                    error.message.orEmpty() else "Не удалось записать черновик на ТСД.")
            }
        }
        val readInput = Runnable { markingReader?.invoke(input.text.toString()) }
        input.setOnEditorActionListener { _, action, event ->
            val enter = event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
                enter && event?.action == android.view.KeyEvent.ACTION_UP) {
                mainHandler.removeCallbacks(readInput)
                readInput.run()
            }
            enter || action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                mainHandler.removeCallbacks(readInput)
                if (!s.isNullOrBlank()) mainHandler.postDelayed(readInput, 260)
            }
        })
        dialog = guardDialog(onDismiss = {
            mainHandler.removeCallbacks(readInput)
            markingReader = null
            markingDialog = null
            confirmation?.dismiss()
        }).setTitle("Полные коды для отчёта о нанесении")
            .setMessage("Сканируйте этикетки для ещё не отправленного отчёта о нанесении. Передайте черновик в помощник для выгрузки.")
            .setView(content)
            .setNegativeButton("Закрыть", null)
            .setNeutralButton("Очистить ТСД", null)
            .setPositiveButton("Передать на ПК", null)
            .create()
        markingDialog = dialog
        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                confirmation = AlertDialog.Builder(this)
                    .setTitle("Удалить черновик с ТСД?")
                    .setMessage("Будут удалены сохранённые здесь полные коды. Если черновик уже принят помощником, его копия останется на ПК.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Удалить") { _, _ ->
                        attempt {
                            clearMarkingDraft()
                            dialog.dismiss()
                            toast("Черновик удалён с ТСД.")
                        }
                    }.show()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val config = pc
                if (config.url.isBlank()) {
                    update("Сначала подключите ПК через QR помощника.")
                    return@setOnClickListener
                }
                if (draft.pendingPcPin != null && draft.pendingPcPin != config.pin) {
                    update("Подключите ПК, на который начали передавать черновик.")
                    return@setOnClickListener
                }
                val pending = draft.copy(pendingPcPin = config.pin)
                try {
                    PcClient.validate(config)
                    saveMarkingDraft(pending)
                } catch (error: Exception) {
                    update("Не удалось подготовить передачу. Проверьте подключение и хранилище ТСД.")
                    return@setOnClickListener
                }
                draft = pending
                markingTransfer = true
                update("Передаю полные коды на ПК…")
                scope.launch {
                    var message = ""
                    try {
                        val cleared = withContext(Dispatchers.IO) { PcClient(config).uploadMarkingDraft(pending.batch) }
                        clearMarkingDraft()
                        dialog.dismiss()
                        toast(if (cleared) "Этот черновик ранее приняли и очистили на ПК."
                            else "Помощник принял ${pending.batch.codes.size} кодов. Откройте раздел «Полные коды для отчёта о нанесении» на ПК.")
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        message = "${error.message.orEmpty()} Черновик сохранён на ТСД."
                        if (!dialog.isShowing && foreground) toast(message)
                    } finally {
                        markingTransfer = false
                        if (dialog.isShowing) update(message)
                    }
                }
            }
            update()
        }
        dialog.show()
    }

    private fun openDeleteScan() = openBoxScan("Удалить набор", "Считайте Data Matrix коробки ранее собранного набора.") { codes ->
        val found = CollectedSetRemoval.matchingBoxes(snapshot, codes)
        require(found.isNotEmpty()) { "Такой коробки нет среди готовых наборов на ТСД." }
        val next: () -> Unit = { chooseSetForRemoval(found) }
        next
    }

    private fun openBoxScan(title: String, message: String, accept: (List<String>) -> (() -> Unit)) {
        if (!foreground || !canScanBoxCodes()) return
        clearScanInput()
        val input = EditText(this).apply {
            hint = "Код коробки"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            showSoftInputOnFocus = false
        }
        lateinit var dialog: AlertDialog
        var openCameraAfterDismiss = false
        val readInput = Runnable { boxReader?.invoke(input.text.toString()) }
        val builder = guardDialog(onDismiss = {
            mainHandler.removeCallbacks(readInput)
            boxReader = null
            boxScanDialog = null
            if (openCameraAfterDismiss) openBoxCamera(accept)
        }).setTitle(title)
            .setMessage(message)
            .setView(input)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Найти", null)
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            builder.setNeutralButton("Камера") { _, _ -> openCameraAfterDismiss = true }
        }
        dialog = builder.create()
        boxScanDialog = dialog
        boxReader = { raw ->
            runCatching { Codes.normalize(raw) to accept(listOf(raw)) }.onSuccess { (code, next) ->
                scanEcho.accept(code, SystemClock.elapsedRealtime())
                boxReader = null
                dialog.dismiss()
                b.root.post { next() }
            }.onFailure {
                toast(it.message ?: "Считайте Data Matrix коробки.")
                input.selectAll()
            }
        }
        input.setOnEditorActionListener { _, action, event ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
                event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_UP) {
                mainHandler.removeCallbacks(readInput)
                readInput.run()
                true
            } else false
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                mainHandler.removeCallbacks(readInput)
                if (runCatching { Codes.normalize(s.toString()) }.isSuccess) mainHandler.postDelayed(readInput, 210)
            }
        })
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { readInput.run() }
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            input.requestFocus()
        }
        dialog.show()
    }

    private fun openBoxCamera(accept: (List<String>) -> (() -> Unit)) {
        if (!foreground || !canScanBoxCodes()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            boxCameraAction = accept
            boxCameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        val plan = CameraSession(Template(), "production", null, null, null, emptyList())
        var lastRejection: String? = null
        cameraDialog = CameraScanDialog(this, plan, null,
            reservedCodes = { emptySet() }, onCheckFirstProfile = { false },
            onOpened = {}, onPacksAccepted = {}, onTestAssembled = {},
            onSave = { _, _, _ -> Result.failure(IllegalStateException("Открыт режим чтения кода коробки")) },
            onDismiss = { cameraDialog = null; if (!isDestroyed && !isFinishing) render() },
            onIdentifyBoxes = { codes ->
                runCatching { accept(codes) }.onSuccess { next ->
                    cameraDialog?.dismiss()
                    b.root.post { next() }
                }.onFailure {
                    val message = it.message
                    if (message != null && message != lastRejection) toast(message)
                    lastRejection = message
                }
            }
        ).also { it.show() }
    }

    private fun describeForRemoval(job: Job): String {
        val session = snapshot.sessions?.let { ledger ->
            ledger.entries.firstOrNull { it.id == ledger.jobSessions[job.id] }
        }
        val title = session?.profile?.title ?: profiles.firstOrNull { WorkSession.matches(it, job) }?.title ?: "Сохранённый набор"
        val environment = if (job.environment == "production") "Реальный контур" else "Песочница"
        return "«${title}» · ИНН ${job.inn}\n${environment} · ${job.children.size} пач.\nКод коробки …${job.setCode.takeLast(8)}"
    }

    private fun openBoxReplacement() = openBoxScan("Заменить код коробки", "Считайте старую этикетку закрытой коробки.") { codes ->
        val found = CollectedSetRemoval.matchingBoxes(snapshot, codes)
        val normalized = codes.mapNotNull { runCatching { Codes.normalize(it) }.getOrNull() }.distinct()
        require(found.isNotEmpty() || normalized.size == 1) { "Оставьте в кадре только старую этикетку коробки." }
        val next: () -> Unit = {
            when (found.size) {
                0 -> readDeferredBoxCode(normalized.single())
                1 -> readNewBoxCode(found.single())
                else -> guardDialog().setTitle("Выберите набор")
                    .setItems(found.map(::describeForRemoval).toTypedArray()) { _, which ->
                        b.root.post { readNewBoxCode(found[which]) }
                    }.setNegativeButton("Отмена", null).show()
            }
        }
        next
    }

    private fun readNewBoxCode(job: Job) {
        if (!foreground || !canScanBoxCodes()) return
        if (!CollectedSetRemoval.canRemove(job) || job.transferStarted == true) {
            readDeferredBoxCode(job.setCode, job)
            return
        }
        if (!canManageBoxCodes()) { toast("Дождитесь завершения передачи наборов."); return }
        scanNewLabel { raw ->
            val code = CollectedSetRemoval.validateNewBox(snapshot, job, raw)
            val next: () -> Unit = {
                if (foreground && canManageBoxCodes()) guardDialog().setTitle("Подтвердить замену этикетки?")
                    .setMessage("${describeForRemoval(job)}\nНовый код …${code.takeLast(8)}.\n\nПодтвердите, что новая этикетка нанесена на эту коробку, а прежний код закрыт.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Заменить") { _, _ -> b.root.post { applyLocalSetChange(job, raw) } }.show()
            }
            next
        }
    }

    private fun scanNewLabel(accept: (String) -> (() -> Unit)) =
        openBoxScan("Считайте новую этикетку", "Используйте свободный код того же GTIN. Пачки остаются в закрытой коробке.") { codes ->
            val candidates = codes.mapNotNull { raw ->
                runCatching { Codes.normalize(raw) }.getOrNull()?.let { it to raw }
            }.groupBy({ it.first }, { it.second })
            require(candidates.size == 1) { "Оставьте в кадре только новую этикетку коробки." }
            val readings = candidates.values.single()
            val raw = readings.firstOrNull { MarkingCode.captured(it) != null } ?: readings.first()
            accept(raw)
        }

    private fun readDeferredBoxCode(old: String, source: Job? = null) {
        val existing = deferredRelabels().firstOrNull { it.oldCode == old &&
            (source == null || it.matches(source)) }
        if (existing != null) {
            showDeferredRelabel(existing)
            return
        }
        scanNewLabel { raw ->
            val draft = DeferredBoxRelabel(old, MarkingCode.captured(raw) ?: Codes.normalize(raw), source?.inn, source?.environment)
            draft.validate()
            require(deferredRelabels().none(draft::conflicts)) { "Одна из этикеток уже есть в очереди замен." }
            source?.let { CollectedSetRemoval.validateNewBox(snapshot, it, raw) }
            val next: () -> Unit = {
                if (foreground && canScanBoxCodes()) guardDialog().setTitle("Сохранить заявку на замену?")
                    .setMessage("Старый код …${old.takeLast(8)} → новый …${draft.newCode.takeLast(8)}.\n\nЗаявка останется на ТСД до подтверждения приёма помощником.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Сохранить заявку") { _, _ ->
                        b.root.post { queueDeferredRelabel(draft) }
                    }.show()
            }
            next
        }
    }

    private fun queueDeferredRelabel(draft: DeferredBoxRelabel) {
        if (!foreground || !canScanBoxCodes()) return
        val queue = deferredRelabels()
        if (queue.size >= 1000) { toast("Очередь замен заполнена. Передайте сохранённые заявки на ПК."); return }
        if (queue.any(draft::conflicts)) { toast("Одна из этикеток уже есть в очереди замен."); return }
        if (saveDeferredRelabels(queue + draft)) {
            toast("Заявка сохранена на ТСД. Ожидают передачи: ${queue.size + 1}.")
            sendDeferredRelabels()
        }
    }

    private fun saveDeferredRelabels(queue: List<DeferredBoxRelabel>): Boolean {
        val next = snapshot.copy(deferredRelabels = queue.takeIf { it.isNotEmpty() })
        if (!persist(next)) return false
        snapshot = next
        relabelIssues.keys.retainAll(queue.toSet())
        render()
        return true
    }

    private fun openDeferredRelabels() {
        val queue = deferredRelabels()
        val dialog = guardDialog().setTitle("Отложенные замены · ${queue.size}")
            .setNegativeButton("Закрыть", null)
            .setNeutralButton("Статус на ПК") { _, _ -> b.root.post { scanRelabelStatus() } }
        if (queue.isEmpty()) {
            dialog.setMessage(relabelDeliveryNote ?: "На ТСД нет заявок, ожидающих передачи.")
        } else {
            dialog.setItems(queue.map { draft ->
                "…${draft.oldCode.takeLast(8)} → …${draft.newCode.takeLast(8)}\n" +
                    (relabelIssues[draft]?.take(160) ?: "Ожидает передачи на ПК")
            }.toTypedArray()) { _, index -> b.root.post { showDeferredRelabel(queue[index]) } }
            dialog.setPositiveButton("Передать все") { _, _ -> b.root.post { sendDeferredRelabels(force = true) } }
        }
        dialog.show()
    }

    private fun showDeferredRelabel(draft: DeferredBoxRelabel) {
        val builder = guardDialog().setTitle("Заявка на замену")
            .setMessage("Старый код …${draft.oldCode.takeLast(8)} → новый …${draft.newCode.takeLast(8)}.\n\n" +
                (relabelIssues[draft] ?: "Заявка сохранена на ТСД до подтверждения приёма ПК."))
            .setNegativeButton("Закрыть", null)
        if (!relabelSending && draft in deferredRelabels()) {
            builder.setPositiveButton("Уточнить набор на ПК") { _, _ -> b.root.post { selectDeferredSource(draft) } }
                .setNeutralButton("Убрать с ТСД") { _, _ -> b.root.post {
                    guardDialog().setTitle("Убрать заявку из очереди ТСД?")
                        .setMessage("Если помощник уже получил заявку, она останется в его очереди.")
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("Убрать") { _, _ -> if (!relabelSending) saveDeferredRelabels(deferredRelabels() - draft) }
                        .show()
                } }
        }
        builder.show()
    }

    private fun selectDeferredSource(draft: DeferredBoxRelabel) {
        if (relabelSending || draft !in deferredRelabels()) return
        if (draft.helperPin != null && !draft.helperPin.equals(pc.pin, true)) {
            toast("Подключите помощник, которому уже передавалась заявка.")
            return
        }
        withBoxPc({ it.findRelabelSources(draft.oldCode).filter { source ->
            draft.helperPin == null || draft.matches(source.job)
        } }, { sources ->
            if (sources.isEmpty()) toast("Помощник ещё не подтвердил этот набор в ЧЗ.")
            else guardDialog().setTitle("Уточните набор по ИНН и контуру")
                .setItems(sources.map { describeForRemoval(it.job) }.toTypedArray()) { _, index ->
                    val job = sources[index].job
                    val revised = draft.copy(inn = job.inn, environment = job.environment)
                    if (!relabelSending && draft in deferredRelabels() && saveDeferredRelabels(deferredRelabels().map { if (it == draft) revised else it })) {
                        b.root.post { sendDeferredRelabels(force = true) }
                    }
                }.setNegativeButton("Закрыть", null).show()
        })
    }

    private fun scanRelabelStatus() = openBoxScan("Статус замены на ПК", "Считайте старый код коробки.") { readings ->
        val codes = readings.mapNotNull { runCatching { Codes.normalize(it) }.getOrNull() }.distinct()
        require(codes.size == 1) { "Оставьте в кадре только старую этикетку коробки." }
        val old = codes.single()
        val next: () -> Unit = {
            withBoxPc({ it.findRelabelSources(old) }, { sources ->
                val statuses = sources.mapNotNull { it.request }
                guardDialog().setTitle("Статус замены на ПК")
                    .setMessage(statuses.joinToString("\n\n") { "Новый код …${it.newCode.takeLast(8)}.\n${it.description}" }
                        .ifEmpty { "Помощник ещё не получил заявку на этот код." })
                    .setPositiveButton("Закрыть", null).show()
            })
        }
        next
    }

    private fun sendDeferredRelabels(force: Boolean = false) {
        if (!foreground || halted || maintenance || relabelSending) return
        val queue = deferredRelabels()
        if (queue.isEmpty()) return
        if (pc.url.isBlank()) {
            if (force) toast("Подключите помощник ПК. Заявки сохранены на ТСД.")
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!force && now < relabelRetryAt) return
        relabelRetryAt = now + 30_000
        val config = pc
        relabelSending = true
        scope.launch {
            var received = 0
            try {
                val client = PcClient(config)
                for (saved in queue) {
                    if (!foreground || halted || maintenance || pc != config) break
                    if (saved !in deferredRelabels()) continue
                    var draft = saved
                    if (draft.helperPin != null && !draft.helperPin.equals(config.pin, true)) {
                        relabelIssues[draft] = "Подключите помощник, которому уже передавалась заявка."
                        continue
                    }
                    val matches = try {
                        withContext(Dispatchers.IO) { client.findRelabelSources(draft.oldCode) }.filter { draft.matches(it.job) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        relabelIssues[draft] = error.message ?: "Помощник ПК недоступен."
                        break
                    }
                    if (!foreground || halted || maintenance || pc != config) break
                    if (matches.size != 1) {
                        relabelIssues[draft] = if (matches.isEmpty()) "ПК ещё не подтвердил старый набор в ЧЗ."
                            else "Найдено несколько наборов. Уточните ИНН и контур в карточке заявки."
                        continue
                    }
                    val source = matches.single()
                    val prior = source.request
                    if (prior != null && prior.newCode != draft.newCode) {
                        relabelIssues[draft] = "Для этой коробки на ПК уже есть заявка с другой этикеткой."
                        continue
                    }
                    if (prior == null) {
                        if (source.job.status != "VERIFIED") {
                            relabelIssues[draft] = "Старый набор уже расформирован. Проверьте его карточку на ПК."
                            continue
                        }
                        val bound = draft.copy(inn = source.job.inn, environment = source.job.environment, helperPin = config.pin)
                        if (bound != draft && !saveDeferredRelabels(deferredRelabels().map { if (it == draft) bound else it })) break
                        draft = bound
                        try {
                            withContext(Dispatchers.IO) { client.requestRelabel(source.job, draft.newScan) }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            relabelIssues[draft] = error.message ?: "ПК не подтвердил приём заявки."
                            if ((error.cause as? PcHttpException)?.code == 400) continue
                            break
                        }
                    }
                    if (halted || maintenance || !saveDeferredRelabels(deferredRelabels() - draft)) break
                    received++
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                queue.firstOrNull { it in deferredRelabels() }?.let {
                    relabelIssues[it] = error.message ?: "Не удалось подключить помощник ПК."
                }
            } finally {
                relabelSending = false
                relabelRetryAt = SystemClock.elapsedRealtime() + 30_000
                if (received > 0) relabelDeliveryNote = "ПК подтвердил приём заявок: $received. Подпишите их в помощнике."
                render()
                if (force && foreground) toast("ПК принял: $received. Осталось на ТСД: ${deferredRelabels().size}.")
            }
        }
    }

    private fun <T> withBoxPc(read: (PcClient) -> T, ready: (T) -> Unit, failed: (String) -> Unit = { toast(it) }) {
        if (!foreground || !canScanBoxCodes()) return
        if (networkBusy) { toast("Отправка или проверка уже выполняется. Повторите через несколько секунд."); return }
        val config = pc
        if (config.url.isBlank()) { toast("Подключите помощник ПК для замены сформированного набора."); return }
        networkBusy = true
        render()
        scope.launch {
            val result = try {
                Result.success(withContext(Dispatchers.IO) { read(PcClient(config)) })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            } finally {
                networkBusy = false
                render()
            }
            if (foreground && pc == config && canManageBoxCodes()) {
                result.fold(ready) { failed(it.message ?: "Не удалось связаться с помощником ПК.") }
            }
        }
    }

    private fun chooseSetForRemoval(matches: List<Job>) {
        if (!foreground || !canRemoveSets()) return
        if (matches.size == 1) {
            confirmSetRemoval(matches.single())
        } else {
            guardDialog().setTitle("Выберите коробку для удаления")
                .setItems(matches.map(::describeForRemoval).toTypedArray()) { _, selected ->
                    b.root.post { confirmSetRemoval(matches[selected]) }
                }.setNegativeButton("Отмена", null).show()
        }
    }

    private fun confirmSetRemoval(job: Job) {
        if (!foreground || !canRemoveSets()) return
        if (!CollectedSetRemoval.canRemove(job)) {
            guardDialog().setTitle("Набор уже передан на ПК")
                .setMessage("${describeForRemoval(job)}\n\n${Labels.status(job.status)}. Переданные наборы удалять с ТСД нельзя.")
                .setPositiveButton("Понятно", null).show()
            return
        }
        val checkOnPc = CollectedSetRemoval.requiresPcCheck(job, pc.url.isNotBlank())
        val warning = if (checkOnPc) "Перед удалением проверю, что этого набора нет в очереди ПК.\n" else ""
        guardDialog().setTitle("Удалить этот набор?")
            .setMessage("${describeForRemoval(job)}\n\n${warning}Набор и его состав исчезнут из очереди ТСД.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ -> b.root.post { applyLocalSetChange(job) } }.show()
    }

    private fun applyLocalSetChange(job: Job, replacement: String? = null) {
        if (!foreground || !canRemoveSets()) return
        val config = pc
        val paired = config.url.isNotBlank()
        if (!CollectedSetRemoval.requiresPcCheck(job, paired)) {
            attempt { commitLocalSetChange(job, paired, absentOnPc = false, replacement = replacement) }
            return
        }
        if (!paired) {
            toast("Подключите помощник ПК, чтобы проверить, был ли набор передан.")
            return
        }
        networkBusy = true
        render()
        scope.launch {
            try {
                val absent = withContext(Dispatchers.IO) { PcClient(config).confirmsAbsent(job.id) }
                if (halted || maintenance || !foreground || pc != config) return@launch
                if (absent) commitLocalSetChange(job, paired, absentOnPc = true, replacement = replacement)
                else toast("Набор найден в очереди помощника ПК. Его копия на ТСД сохранена.")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast(error.message ?: "Действие с набором не выполнено.")
            } finally {
                networkBusy = false
                render()
            }
        }
    }

    private fun commitLocalSetChange(job: Job, paired: Boolean, absentOnPc: Boolean, replacement: String?) {
        val next = if (replacement == null) CollectedSetRemoval.remove(snapshot, job, paired, absentOnPc)
            else CollectedSetRemoval.replaceBox(snapshot, job, replacement, paired, absentOnPc)
        if (!persist(next)) return
        snapshot = next
        val message = if (replacement == null) "Набор удалён из очереди." else "Код коробки заменён. В наборе ${job.children.size} пач."
        showScanResult(message)
        toast(message)
    }

    private var dismissedCameraProfileGtin: String? = null

    private fun checkFirstBoxProfile(codes: List<String?>, camera: Boolean): Boolean {
        if (!SessionAccounting.awaitingFirstBox(snapshot) || dialogDepth > 0) return false
        val current = work.profile ?: return false
        val sessionId = SessionAccounting.active(snapshot)?.id ?: return false
        val match = FirstBoxProfile.find(codes, current, profiles, camera) ?: return false
        if (camera && dismissedCameraProfileGtin == match.gtin) return false
        var selectedCandidate = match.candidates.indexOfFirst { it.environment == current.environment }.coerceAtLeast(0)
        var accepted: OrganizationProfile? = null
        val labels = match.candidates.map {
            "${it.title} · ИНН ${it.inn} · ${if (it.environment == "production") "реальный контур" else "песочница"}"
        }
        val builder = guardDialog(onDismiss = {
            val nextProfile = accepted
            if (nextProfile == null) {
                if (camera) dismissedCameraProfileGtin = match.gtin
                showScanResult("Профиль «${current.title}» оставлен. Считайте коробку из этого профиля.")
            } else attempt {
                check(work.profile == current && nextProfile in profiles) { "Профиль изменился. Повторите сканирование." }
                val next = SessionAccounting.changeProfileBeforeFirstBox(snapshot, sessionId, nextProfile)
                if (!persist(next)) return@attempt
                snapshot = next
                work.leave(null)
                work.enter(checkNotNull(SessionAccounting.active(next)).profile, null)
                selected = profiles.indexOf(nextProfile)
                b.spinnerProfiles.setSelection(selected)
                dismissedCameraProfileGtin = null
                if (camera) cameraSession()?.let { cameraDialog?.replaceFirstProfile(it) }
                showScanResult("Выбран профиль «${nextProfile.title}». Считайте коробку.")
            }
        }).setTitle("Сменить профиль по GTIN ${match.gtin}?")
            .setNegativeButton("Нет", null)
            .setPositiveButton("Да") { _, _ -> accepted = match.candidates[selectedCandidate] }
        if (labels.size == 1) {
            builder.setMessage("Сейчас выбран «${current.title}» · ИНН ${current.inn}.\n\nПодходит: ${labels.single()}.")
        } else {
            builder.setSingleChoiceItems(labels.toTypedArray(), selectedCandidate) { _, which -> selectedCandidate = which }
        }
        builder.show()
        return true
    }

    private fun cameraSession(): CameraSession? {
        val profile = work.profile ?: return null
        if (!SessionAccounting.ready(snapshot) || halted || maintenance || pairMode || dialogDepth > 0) return null
        val current = snapshot.current
        return CameraSession(profile.template, profile.environment, SessionAccounting.active(snapshot)?.id, current?.id,
            current?.setCode, current?.children.orEmpty().toList())
    }

    private fun openPhoneCamera(savedState: Bundle? = null) {
        if (!canReceive()) return
        val plan = cameraSession() ?: return
        if (plan.template.setGtin in plan.template.expected) {
            toast("GTIN коробки и пачек совпадают. Используйте поочерёдное сканирование.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        pauseFlow()
        clearScanInput()
        hideKeyboard()
        dismissedCameraProfileGtin = null
        cameraDialog = CameraScanDialog(this, plan, savedState,
            reservedCodes = { environment -> CollectionScan.reservedCodes(snapshot, environment) },
            onCheckFirstProfile = { codes -> checkFirstBoxProfile(codes, camera = true) },
            onOpened = { scanFeedback?.playCamera(ScanSignal.OPENED) },
            onPacksAccepted = { count -> scanFeedback?.playCameraPacks(count) },
            onTestAssembled = { scanFeedback?.playCamera(ScanSignal.COMPLETED) },
            onSave = ::saveCameraBatch,
            onTestMode = { scanFeedback?.warnTestMode() },
            onWorkingDraft = ::updateCatalogDraft,
            onDismiss = {
                scanFeedback?.clearCameraBeeps()
                catalogDraft = null
                cameraDialog = null
                if (!isDestroyed && !isFinishing) render()
            },
        ).also { it.show() }
    }

    private fun saveCameraBatch(plan: CameraSession, codes: List<String>, fullCodes: Map<String, String>): Result<CameraSession?> = runCatching {
        check(foreground && plan == cameraSession()) { "Рабочий набор изменился. Откройте камеру заново." }
        val result = CollectionScan.completeCameraBatch(snapshot, checkNotNull(work.profile), codes, fullCodes)
        check(persist(result.snapshot)) { "Не удалось сохранить набор. Проверьте состояние очереди." }
        snapshot = result.snapshot
        catalogDraft = null
        workScreen.savedCompletion(snapshot)
        showScanResult(result.message, signal = ScanSignal.COMPLETED)
        log(result.message)
        scanFeedback?.playCamera(ScanSignal.COMPLETED)
        cameraSession()
    }
    private fun savedScanVoice() = if(prefs.getString("scan_voice_type",null)==ScanVoice.FEMALE.name) ScanVoice.FEMALE else ScanVoice.ORIGINAL

    private fun canReceiveBluetoothFile() = work.profile==null && !halted && !maintenance && !editorOpen && !networkBusy

    private fun showBluetoothShare(profile:OrganizationProfile){
        if(halted || maintenance || editorOpen || networkBusy)return
        val eligible=snapshot.jobs.filter{BluetoothTransfers.canShare(it) && WorkSession.matches(profile,it)}.asReversed()
        val labels=listOf("Только профиль")+eligible.map{
            "Набор …${it.setCode.takeLast(8)} · ${it.children.size} пачек"
        }
        var selectedItem=0
        guardDialog().setTitle("Передать копию на другой ТСД")
            .setSingleChoiceItems(labels.toTypedArray(),0){_,position->selectedItem=position}
            .setNegativeButton("Отмена",null)
            .setPositiveButton("Выбрать Bluetooth"){_,_->attempt{
                val job=if(selectedItem==0)null else {
                    snapshot.jobs.firstOrNull{it.id==eligible[selectedItem-1].id && BluetoothTransfers.canShare(it)}
                        ?: error("Набор уже передан помощнику. Выберите другой.")
                }
                val file=File(getExternalFilesDir(null),"CHZ-transfer-${job?.id ?: java.util.UUID.randomUUID()}.txt")
                file.writeText(BluetoothTransfers.encode(BluetoothTransfer(profile,job)),Charsets.UTF_8)
                share(file,"text/plain")
            }}.show()
    }

    private fun feedbackSettings(){
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(24,12,24,12)}
        val sound=CheckBox(this).apply{text="Короткие звуковые сигналы";isChecked=prefs.getBoolean("scan_sound",true)}
        val voice=CheckBox(this).apply{text="Голос при сканировании и в предупреждениях";isChecked=prefs.getBoolean("scan_voice",true)}
        val male=RadioButton(this).apply{id=View.generateViewId();text="Мужской (прежний)"}
        val female=RadioButton(this).apply{id=View.generateViewId();text="Женский"}
        val choices=RadioGroup(this).apply{
            orientation=RadioGroup.VERTICAL
            addView(male)
            addView(female)
            check(if(savedScanVoice()==ScanVoice.FEMALE)female.id else male.id)
        }
        fun selected() = if(choices.checkedRadioButtonId==female.id)ScanVoice.FEMALE else ScanVoice.ORIGINAL
        val note=TextView(this).apply{setPadding(0,12,0,12)}
        fun showVoiceStatus(){
            note.text="${scanFeedback?.status(selected()).orEmpty()}\nГромкость — мультимедиа ТСД."
        }
        val preview=Button(this).apply{
            text="Прослушать голос"
            setOnClickListener{
                showVoiceStatus()
                if(scanFeedback?.preview(selected())!=true)toast(scanFeedback?.status(selected()).orEmpty())
            }
        }
        choices.setOnCheckedChangeListener{_,_->showVoiceStatus()}
        showVoiceStatus()
        listOf(sound,voice,choices,preview,note).forEach{layout.addView(it)}
        guardDialog(onDismiss={scanFeedback?.stopSpeech()}).setTitle("Звук и голос").setView(layout).setNegativeButton("Отмена",null)
            .setPositiveButton("Сохранить"){_,_->attempt{
                val voiceType=selected()
                if(voiceType==ScanVoice.FEMALE && voice.isChecked && scanFeedback?.available(voiceType)!=true){
                    toast(scanFeedback?.status(voiceType).orEmpty())
                    return@attempt
                }
                check(prefs.edit().putBoolean("scan_sound",sound.isChecked).putBoolean("scan_voice",voice.isChecked)
                    .putString("scan_voice_type",voiceType.name).commit()){"Не удалось сохранить настройки сигналов"}
                scanFeedback?.configure(sound.isChecked,voice.isChecked,voiceType)
            }}.show()
    }
    private fun renderQueueViews(){
        val options=QueueViews.options(snapshot)
        if(options!=historyOptions){
            historyOptions=options
            historySession=historySession?.takeIf{id->options.any{it.id==id}} ?: SessionAccounting.active(snapshot)?.id ?: options.firstOrNull()?.id
            b.spinnerSessionHistory.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,options)
            b.spinnerSessionHistory.setSelection(options.indexOfFirst{it.id==historySession}.coerceAtLeast(0))
        }
        b.spinnerSessionHistory.visibility=if(queueView==QueueView.HISTORY)View.VISIBLE else View.GONE
        val data=QueueViews.select(snapshot,queueView,historySession)
        b.tvQueueSelection.text=data.title;b.tvTotalCompletedSets.text=data.summary;b.tvQueue.text=QueueViews.describe(data)
    }
    private fun showQueueViewer(){
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(20,8,20,8)}
        val mode=Spinner(this).apply{adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,QueueView.values().map{it.label});setSelection(QueueView.ALL.ordinal)}
        val options=QueueViews.options(snapshot)
        val history=Spinner(this).apply{adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,options)}
        val summary=TextView(this).apply{setPadding(0,8,0,8);textSize=15f}
        val content=TextView(this).apply{setPadding(0,8,0,8);textSize=15f;setTextIsSelectable(true)}
        val scroll=ScrollView(this).apply{addView(content)}
        layout.addView(mode);layout.addView(history);layout.addView(summary)
        layout.addView(scroll,LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,(resources.displayMetrics.heightPixels*0.45f).toInt()))
        fun update(){
            val view=QueueView.values().getOrNull(mode.selectedItemPosition) ?: QueueView.ALL
            history.visibility=if(view==QueueView.HISTORY)View.VISIBLE else View.GONE
            val data=QueueViews.select(snapshot,view,options.getOrNull(history.selectedItemPosition)?.id)
            summary.text=data.title+"\n"+data.summary;content.text=QueueViews.describe(data)
        }
        val onSelection=object:AdapterView.OnItemSelectedListener{
            override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long){update()}
            override fun onNothingSelected(parent:AdapterView<*>?){}
        }
        mode.onItemSelectedListener=onSelection;history.onItemSelectedListener=onSelection;update()
        guardDialog().setTitle("Наборы и история сессий").setView(layout).setPositiveButton("Закрыть",null).show()
    }
    private fun transferStatus(message: String) {
        b.tvTransferStatus.text = message
        b.tvTransferStatus.visibility = View.VISIBLE
        log(message)
    }

    private fun sync(upload:Boolean,notify:Boolean, profile:OrganizationProfile? = if(upload)work.profile else null) {
        if(halted||maintenance||dialogDepth>0)return
        val config = pc
        if(config.url.isBlank()){if(notify)connectDialog();return}
        if (upload && profile == null) return
        if (networkBusy) {
            if (upload && readingPcStatuses && pendingPcTransfer == null) {
                pendingPcTransfer = checkNotNull(profile) to config
                transferStatus("Запрос принят. Передача начнётся после текущего запроса статуса.")
                render()
            }
            return
        }
        val toUpload=if(upload)snapshot.jobs.filter{
            WorkSession.matches(checkNotNull(profile),it) && ((!it.uploaded && it.status=="LOCAL_READY") ||
                (it.uploaded && !it.fullCodes.isNullOrEmpty() && it.fullCodesOnPc!=true))
        }.sortedBy { it.uploaded } else emptyList()
        val toRead=if(upload) emptyList() else statusReads.batch(snapshot.jobs,includeVerified=notify)
        if(toUpload.isEmpty()&&toRead.isEmpty()){
            if (upload) {
                val waitingElsewhere=snapshot.jobs.count { !it.uploaded && it.status=="LOCAL_READY" }
                val message=if(waitingElsewhere>0) "У «${profile?.title}» нет наборов для отправки. В других профилях готовы: $waitingElsewhere."
                else "У «${profile?.title}» нет готовых наборов для передачи."
                transferStatus(message)
            } else if(notify)toast("Нет новых наборов или незавершённых отправок")
            return
        }
        readingPcStatuses = !upload
        if (upload) transferStatus("Передаю наборы «${profile?.title}» на ${config.url}: 0/${toUpload.size}.")
        networkBusy=true;render()
        scope.launch {
            var accepted = 0
            var newAccepted = 0
            var unconfirmedFull = 0
            var failed = 0
            var firstProblem: String? = null
            fun transferSummary() =
                "ПК подтвердил $accepted из ${toUpload.size} наборов · новых $newAccepted" +
                    (if (failed>0) " · отклонено $failed" else "") +
                    (if (unconfirmedFull>0) " · полные коды не подтверждены для $unconfirmedFull" else "") + "."
            try {
                val client=PcClient(config)
                for((index,job) in toUpload.withIndex()){
                    if(halted || maintenance)break
                    val request = if (job.uploaded || job.transferStarted == true) job else job.copy(transferStarted = true)
                    if (request !== job) {
                        val next = snapshot.copy(jobs = snapshot.jobs.map { if (it.id == job.id) request else it }.toMutableList())
                        if (!persist(next)) break
                        snapshot = next
                    }
                    b.tvTransferStatus.text = "Передаю набор ${index+1}/${toUpload.size} на ${config.url}."
                    val reply = try {
                        withContext(Dispatchers.IO){client.upload(request,existingOnly=request.uploaded)}
                    } catch (error: IllegalStateException) {
                        val http = generateSequence<Throwable>(error) { it.cause }.take(6)
                            .filterIsInstance<PcHttpException>().firstOrNull()
                        if (error is PcUnconfirmedTransferException || http?.code !in setOf(400,404,409,410,422)) throw error
                        failed++
                        if (firstProblem == null) firstProblem = error.message
                        continue
                    }
                    if(halted || maintenance || !applyReply(request,reply))break
                    accepted++
                    if (!request.uploaded) newAccepted++
                    if (!request.fullCodes.isNullOrEmpty() && reply.fullCodesOnPc != true) unconfirmedFull++
                }
                if (upload) {
                    val detail = firstProblem?.let { " Первый отказ. $it" }.orEmpty()
                    val remaining = if (halted || maintenance) " Передача остановлена." else ""
                    val saved = if (accepted < toUpload.size || unconfirmedFull > 0) " Данные остались на ТСД." else ""
                    transferStatus(transferSummary() + detail + remaining + saved)
                    return@launch
                }
                if(halted || maintenance)return@launch
                val report=statusReads.readBatch(toRead,
                    read={job->withContext(Dispatchers.IO){client.status(job.id)}},
                    apply={job,reply->applyReply(job,reply)},shouldStop={halted||maintenance||pendingPcTransfer!=null})
                if(report.stopped)return@launch
                if(report.blockingFailure!=null){
                    if(notify && report.checked>0)log("Перед остановкой проверено статусов: ${report.checked}. Сохранённые результаты остаются в очереди.")
                    throw report.blockingFailure
                }
                if(notify){
                    log("Статусы с ПК: проверено ${report.checked}; не удалось проверить ${report.skipped}.")
                    if(report.skipped>0)toast("Не все статусы обновлены: ${report.skipped}. ${report.firstSkipped?.message.orEmpty()}\nДругие наборы проверены; очередь сохранена.")
                }
            }catch(e:CancellationException){throw e}
             catch(e:Exception){
                 if(upload)transferStatus(transferSummary()+" ${e.message.orEmpty()} Данные остались на ТСД.")
                 else if(notify){log("Связь с ПК: ${e.message}. Очередь сохранена.");toast("${e.message}\nНаборы не удалены")}
             }
            finally{
                networkBusy=false
                readingPcStatuses=false
                val queued=pendingPcTransfer
                pendingPcTransfer=null
                render()
                if(queued!=null && !halted && !maintenance && !isFinishing && !isDestroyed){
                    if(pc==queued.second && dialogDepth==0)sync(true,true,queued.first)
                    else transferStatus("Нажмите «Передать наборы» ещё раз после закрытия текущего окна.")
                }
            }
        }
    }

    private fun updateCatalogDraft(box: String?, children: List<String>) {
        val profile = work.profile
        catalogDraft = if (box == null || profile == null) null else {
            val id = snapshot.current?.takeIf { it.setCode == box }?.id
                ?: catalogDraft?.takeIf { it.setCode == box }?.id ?: java.util.UUID.randomUUID().toString()
            CatalogEntry(id, profile.environment, profile.inn, "COLLECTING", box, children, null)
        }
    }

    private fun publishCatalog(force: Boolean = false) {
        val config = pc
        val now = SystemClock.elapsedRealtime()
        if (config.url.isBlank() || halted || maintenance || catalogBusy || (!force && now < catalogRetryAt)) return
        val draft = catalogDraft ?: snapshot.current?.takeIf { it.setCode.isNotEmpty() }?.let(::CatalogEntry)
        val entries = snapshot.jobs.map(::CatalogEntry) + listOfNotNull(draft)
        val sent = config to entries
        if (!force && sent == catalogSent && now < catalogRefreshAt) return
        catalogBusy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { PcClient(config).publishCatalog(catalogDevice, catalogLabel, entries) }
                catalogSent = sent
                catalogRefreshAt = SystemClock.elapsedRealtime() + 300_000L
                if (force) toast("Копия обновлена · $catalogLabel")
                if (catalogReplica == null) refreshCatalogReplica(force = true)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                catalogRetryAt = SystemClock.elapsedRealtime() + 45_000L
                if (force) toast(error.message ?: "Не удалось обновить общую базу.")
            } finally { catalogBusy = false }
        }
    }

    private fun currentCatalogReplica() = catalogReplica?.takeIf { it.helperPin.equals(pc.pin, true) }

    private fun refreshCatalogReplica(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (halted || maintenance || catalogDownloading || (!force && now < catalogPollAt)) return
        catalogPollAt = now + 30_000L
        catalogDownloading = true
        catalogSearchDialog?.setMessage(catalogHeader())
        val config = pc
        scope.launch {
            try {
                if (!catalogFileLoaded) {
                    catalogReplica = withContext(Dispatchers.IO) { catalogFile.load() }
                    catalogFileLoaded = true
                    catalogSearchDialog?.setMessage(catalogHeader())
                }
                if (config.url.isBlank()) return@launch
                val previous = catalogReplica
                val received = withContext(Dispatchers.IO) {
                    val result = PcClient(config).downloadCatalog(previous)
                    coroutineContext.ensureActive()
                    if (previous == null || previous.helperPin != result.helperPin || previous.revision != result.revision) {
                        catalogFile.save(result)
                    }
                    result
                }
                if (pc == config) {
                    catalogReplica = received
                    catalogDownloadError = null
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (pc == config) catalogDownloadError = error.message ?: "Не удалось обновить копию с ПК."
            } finally {
                catalogDownloading = false
                catalogSearchDialog?.setMessage(catalogHeader())
            }
        }
    }

    private fun catalogHeader(): String {
        val saved = currentCatalogReplica()
        val state = if (saved == null) "Полной копии пока нет." else {
            val date = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(saved.downloadedAt))
            val sources = saved.devices.joinToString("\n") { "${it.label} · ${it.count}" }
            "На устройстве: ${saved.entries.size} наборов · копия от $date" + if (sources.isEmpty()) "" else "\n$sources"
        }
        return listOfNotNull(state, if (catalogDownloading) "Сверяю базу с ПК…" else catalogDownloadError,
            "Каждый код с новой строки. Это устройство: $catalogLabel").joinToString("\n\n")
    }

    private fun showCatalogSearch() {
        if (pc.url.isBlank()) {
            connectDialog()
            return
        }
        val input = EditText(this).apply {
            hint = "Код пачки, коробки или серийный номер"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val builder = guardDialog(onDismiss = { catalogSearchDialog = null }).setTitle("Общие наборы и поиск пачек")
            .setMessage(catalogHeader())
            .setView(input)
            .setPositiveButton("Найти") { _, _ ->
                val codes = input.text.lineSequence().filter { it.isNotBlank() }.toList()
                readCatalog(codes)
            }
            .setNegativeButton("Все наборы") { _, _ -> readCatalog(emptyList()) }
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            builder.setNeutralButton("Камера") { _, _ -> b.root.post { openCatalogCamera() } }
        }
        catalogSearchDialog = builder.show()
        publishCatalog()
        refreshCatalogReplica(force = true)
    }

    private fun openCatalogCamera() {
        if (!foreground || cameraDialog != null || catalogCameraStarting) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            catalogCameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        catalogCameraStarting = true
        val snapshot = currentCatalogReplica()
        scope.launch {
            try {
                val known = withContext(Dispatchers.Default) { snapshot?.markingCodes() }
                if (!foreground || cameraDialog != null) return@launch
                hideKeyboard()
                val plan = CameraSession(Template(), "production", null, null, null, emptyList())
                cameraDialog = CameraScanDialog(this@MainActivity, plan, null, reservedCodes = { emptySet() },
                    onCheckFirstProfile = { false }, onOpened = {}, onPacksAccepted = {}, onTestAssembled = {},
                    onSave = { _, _, _ -> Result.failure(IllegalStateException("Открыт поиск пачек")) },
                    onDismiss = { cameraDialog = null }, onCatalogCodes = { readCatalog(it, replica = snapshot ?: currentCatalogReplica()) },
                    catalogKnownCodes = known).also { it.show() }
            } finally { catalogCameraStarting = false }
        }
    }

    private fun readCatalog(codes: List<String>, cursor: String? = null, alreadyFound: Set<String> = emptySet(),
                            replica: CatalogSnapshot? = currentCatalogReplica()) {
        if (codes.size > 50) { toast("За один поиск можно обработать до 50 кодов."); return }
        val config = pc
        scope.launch {
            try {
                val page = withContext(Dispatchers.IO) { replica?.page(codes, cursor) ?: PcClient(config).readCatalog(codes, cursor) }
                if (foreground && !isFinishing) showCatalogPage(page, codes, alreadyFound, replica)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { toast(error.message ?: "Не удалось прочитать общую базу.") }
        }
    }

    private fun showCatalogPage(page: CatalogPage, codes: List<String>, alreadyFound: Set<String>, replica: CatalogSnapshot?) {
        val found = alreadyFound + page.items.flatMap { it.matchedCodes.orEmpty() }
        val absent = if (page.cursor == null) page.searched.filterNot(found::contains) else emptyList()
        val title = if (page.items.isEmpty()) "Наборы не найдены" else "${if (replica == null) "Наборы с ПК" else "Наборы из копии"} · ${page.items.size}"
        val dialog = guardDialog().setTitle(title).setNegativeButton("Поиск") { _, _ -> showCatalogSearch() }
        if (page.items.isNotEmpty() || absent.isNotEmpty()) {
            val rows = page.items.map { "${it.setCode}\n${it.summary()}" } +
                listOfNotNull("Не найдено кодов: ${absent.size}".takeIf { absent.isNotEmpty() })
            dialog.setItems(rows.toTypedArray()) { _, index ->
                val entry = page.items.getOrNull(index)
                val detail = entry?.let {
                    listOfNotNull(it.setCode, it.summary(), "ИНН ${it.inn} · ${it.environment}",
                        it.documentId?.let { id -> "Документ $id" }, it.children.joinToString("\n")).joinToString("\n\n")
                } ?: absent.joinToString("\n")
                guardDialog().setTitle(if (entry == null) "Не найдены в общей базе" else "Состав набора")
                    .setMessage(detail).setPositiveButton("К списку") { _, _ -> showCatalogPage(page, codes, alreadyFound, replica) }.show()
            }
        }
        page.cursor?.let { next -> dialog.setPositiveButton("Дальше") { _, _ -> readCatalog(codes, next, found, replica) } }
        dialog.show()
    }
    private fun applyReply(original:Job,reply:Job):Boolean {
        val next=PcReplyCommit.apply(snapshot,original,reply){persist(it)} ?: return false
        if(next!==snapshot){snapshot=next;render()}
        return true
    }
    private fun connectDialog(){
        if (checkingPcConnection) return
        pairMode=false;pauseFlow()
        val layout=LinearLayout(this);layout.orientation=LinearLayout.VERTICAL;layout.setPadding(24,12,24,12)
        val url=EditText(this).apply{hint="https://192.168.1.10:18765";setText(pc.url)}
        val key=EditText(this).apply{hint="Ключ подключения к ПК";setText(pc.key);inputType=129}
        val pin=EditText(this).apply{hint="SHA-256 сертификата ПК (64 символа)";setText(pc.pin)}
        listOf(url,key,pin).forEach{layout.addView(it)}
        val hasCamera = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        var scanAfterDismiss: (() -> Unit)? = null
        val dialog = guardDialog(onDismiss = {
            scanAfterDismiss?.let { startScan -> b.root.post { startScan() } }
        }).setTitle("Подключить помощник ПК").setView(layout)
            .setNegativeButton("Отмена", null)
            .setNeutralButton(if (hasCamera) "Камера QR" else "Сканировать QR") { _, _ ->
                scanAfterDismiss = if (hasCamera) ::openPairingCamera else ::startHardwarePairing
            }
            .setPositiveButton("Проверить и сохранить"){_,_->attempt{val c=PcConfig(url.text.toString().trim().trimEnd('/'),key.text.toString().trim(),pin.text.toString().trim());testAndSavePc(c)}}.create()
        if (hasCamera && Build.MODEL.startsWith("M3", ignoreCase = true)) {
            layout.addView(Button(this).apply {
                text = "QR аппаратным сканером"
                setOnClickListener {
                    scanAfterDismiss = ::startHardwarePairing
                    dialog.dismiss()
                }
            })
        }
        dialog.show()
    }

    private fun startHardwarePairing() {
        if (!foreground || halted || maintenance) return
        pairMode = true
        render()
        toast("Отсканируйте QR из окна помощника ПК")
        startSoftwareScanTrigger()
    }

    private fun readPcPairing(raw: String): PcConfig {
        require(raw.length <= 4096) { "Слишком длинный QR подключения" }
        val code = Codes.withoutPrefix(raw)
        require(code.startsWith("CZPAIR1:")) { "Это не QR подключения из помощника ПК" }
        val decoded = Base64.decode(code.removePrefix("CZPAIR1:"), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val config = requireNotNull(gson.fromJson(String(decoded, Charsets.UTF_8), PcConfig::class.java)) { "QR подключения повреждён" }
        PcClient.validate(config)
        return config
    }

    private fun confirmPcPairing(config: PcConfig) {
        guardDialog().setTitle("Подключить этот ПК?")
            .setMessage("Адрес: ${config.url}\nSHA-256: ${config.pin}\n\nСверьте адрес и отпечаток с экраном ПК.")
            .setNegativeButton("Отмена", null).setPositiveButton("Подключить") { _, _ -> testAndSavePc(config) }.show()
    }

    private fun openPairingCamera() {
        if (!foreground || halted || maintenance || dialogDepth > 0 || cameraDialog != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pairingCameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        hideKeyboard()
        val plan = CameraSession(Template(), "production", null, null, null, emptyList())
        cameraDialog = CameraScanDialog(this, plan, null, reservedCodes = { emptySet() },
            onCheckFirstProfile = { false }, onOpened = {}, onPacksAccepted = {}, onTestAssembled = {},
            onSave = { _, _, _ -> Result.failure(IllegalStateException("Открыто подключение помощника")) },
            onDismiss = { cameraDialog = null },
            onPairingQr = { code ->
                runCatching { readPcPairing(code) }.fold(onSuccess = { config ->
                    cameraDialog?.dismiss()
                    b.root.post { if (foreground && !isFinishing) confirmPcPairing(config) }
                    null
                }, onFailure = { "QR подключения повреждён или содержит неверный адрес." })
            }).also { it.show() }
    }
    private fun testAndSavePc(config: PcConfig) {
        if (checkingPcConnection) return
        PcClient.validate(config)
        checkingPcConnection = true
        pcConnectionFeedback = "Проверяю ${config.url}…"
        render()
        scope.launch {
            try {
                withContext(Dispatchers.IO) { PcClient(config).ping() }
                check(prefs.edit().putString("pc_connection", gson.toJson(config)).commit()) {
                    "Помощник ответил, но не удалось сохранить адрес подключения."
                }
                pc = config
                pcConnectionFeedback = null
                log("Связь с помощником подтверждена: ${config.url}")
                toast("Помощник ответил. Подключение сохранено.")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val feedback = "${config.url}. ${error.message.orEmpty()}"
                pcConnectionFeedback = feedback
                log("Проверка подключения. $feedback")
                toast("Подключение не подтверждено. Подробности под кнопкой подключения.")
            } finally {
                checkingPcConnection = false
                render()
            }
        }
    }
    private fun persist(next:Snapshot=snapshot):Boolean=try{store.save(next);true}catch(e:Exception){storageFailure(e);false}
    private fun readStoredQueue():Snapshot=try{store.load()}catch(e:Exception){storageFailure(e);throw e}
    private fun readStoredProfiles():ProfileData=try{profileStore.repository.load()}catch(e:Exception){storageFailure(e);throw e}
    private fun storageFailure(e:Exception){
        halted=true;pauseFlow()
        guardDialog().setTitle("Сканирование остановлено: ошибка хранения")
            .setMessage("${e.message}\nНе удаляйте приложение и его данные. Очередь не будет перезаписана пустой.")
            .setPositiveButton("Понятно",null).show();render()
    }
    private fun render(){
        b.btnResumeAfterUpdate.visibility=if(maintenance)View.VISIBLE else View.GONE
        val j=snapshot.current;val p=work.profile;val locked=p!=null||j!=null||halted
        val softInputState=if(p!=null) WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            else WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        val softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or softInputState
        if(window.attributes.softInputMode!=softInputMode)window.setSoftInputMode(softInputMode)
        val sessionReady=SessionAccounting.ready(snapshot)
        val screenState=if(p==null)WorkScreenState.NEUTRAL else workScreen.visibleState(snapshot,SystemClock.elapsedRealtime())
        val night=(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES
        val colors=workScreen.colors(screenState,night)
        b.root.setBackgroundColor(colors.background);b.workPage.setBackgroundColor(colors.background)
        b.tvAppVersion.setTextColor(colors.foreground)
        listOf(b.tvWorkProfile,b.tvWorkSession,b.tvScanState,b.tvFlowState,b.tvScanHeader,b.tvCurrentSet,b.tvProgress,
            b.tvQueueHeader,b.tvQueueSelection,b.tvTotalCompletedSets,b.tvNoSignature,b.tvTransferStatus,b.tvQueue,b.tvLog).forEach{it.setTextColor(colors.foreground)}
        b.profilePage.visibility=if(p==null)View.VISIBLE else View.GONE
        b.workPage.visibility=if(p!=null)View.VISIBLE else View.GONE
        b.tvScanResult.visibility=if(p!=null)View.VISIBLE else View.GONE
        b.tvLargeProgress.visibility=if(p!=null && j!=null)View.VISIBLE else View.GONE
        b.tvLargeProgress.setTextColor(colors.foreground)
        if(j!=null){
            val collected=j.children.size
            val expected=j.template.expected.values.sum()
            b.tvLargeProgress.text="$collected/$expected"
            b.tvLargeProgress.contentDescription="Добавлено пачек: $collected из $expected"
        }
        b.tvScanResult.text=if(halted)"Сканирование остановлено: ошибка сохранения." else if(p!=null&&!sessionReady)"Нажмите «Начать новую сессию»." else if(screenState==WorkScreenState.DUPLICATE && lastScanSignal!=ScanSignal.DUPLICATE)"Дубль: код уже учтён." else scanResult.ifBlank{
            if(j!=null)"Набор открыт. Продолжайте сканировать пачки."
            else if(workScreen.savedState(snapshot)==WorkScreenState.COMPLETE)"Набор собран и сохранён на ТСД. Можно сканировать следующий."
            else "Готово к сканированию набора."
        }
        val resultColors=if(halted || scanResultError&&lastScanSignal!=ScanSignal.DUPLICATE)
            workScreen.colors(WorkScreenState.DUPLICATE,night) else colors
        b.tvScanResult.setTextColor(resultColors.foreground)
        b.tvScanResult.setBackgroundColor(resultColors.background)
        b.profileEditor.visibility=if(editorOpen)View.VISIBLE else View.GONE
        b.btnProfileActions.visibility=if(editorOpen)View.GONE else View.VISIBLE
        b.btnProfileActions.text=if(profileActionsOpen)"Скрыть управление профилями" else "Управление профилями"
        b.profileActions.visibility=if(profileActionsOpen && !editorOpen)View.VISIBLE else View.GONE
        b.btnStartWork.text=if(editorOpen)"Сохранить и начать работу" else "Начать работу"
        b.btnStartWork.isEnabled=p==null&&!halted&&!maintenance
        b.btnViewQueue.isEnabled=!editorOpen&&!halted
        b.btnRemoveSet.isEnabled=canRemoveSets()
        b.btnRemoveSetFromProfiles.isEnabled=canRemoveSets()
        b.btnReplaceBox.isEnabled=canScanBoxCodes()
        b.btnReplaceBoxFromProfiles.isEnabled=canScanBoxCodes()
        val relabelTitle = "Отложенные замены · ${deferredRelabels().size}"
        b.btnDeferredRelabels.text = relabelTitle
        b.btnDeferredRelabelsFromProfiles.text = relabelTitle
        b.btnDeferredRelabels.isEnabled = canScanBoxCodes()
        b.btnDeferredRelabelsFromProfiles.isEnabled = canScanBoxCodes()
        b.btnRefreshFromProfiles.isEnabled=!editorOpen&&!halted&&!maintenance&&!networkBusy
        val updateAvailable = !editorOpen && !halted && !maintenance && !networkBusy && !updateBusy
        b.btnCheckUpdate.isEnabled = updateAvailable
        b.btnUpdateFromProfiles.isEnabled = updateAvailable
        b.btnUpdateFromProfiles.visibility = if (editorOpen) View.GONE else View.VISIBLE
        b.btnEditProfile.isEnabled=!locked
        b.btnNewProfile.isEnabled=!locked&&!editorOpen
        b.btnDuplicateProfile.isEnabled=!locked&&!editorOpen
        b.btnBackupAll.isEnabled=!halted&&!networkBusy&&!editorOpen
        b.btnExportProfiles.isEnabled=!halted
        b.btnImportProfiles.isEnabled=p==null&&!halted&&!editorOpen
        b.btnSaveProfilesToCloud.isEnabled=p==null&&!halted&&!editorOpen&&!maintenance
        b.btnImportQueue.isEnabled=p==null&&!halted&&!editorOpen&&SessionAccounting.emptyForImport(snapshot)
        b.btnShareProfileToTsd.isEnabled=p==null&&!halted&&!maintenance&&!editorOpen&&!networkBusy
        b.btnShareSetToTsd.isEnabled=p!=null&&!halted&&!maintenance&&!networkBusy
        b.btnReceiveFromTsd.isEnabled=canReceiveBluetoothFile()
        val chosen=profiles.getOrNull(selected)
        b.tvProfileSummary.text=chosen?.let{"${it.title}\nИНН: ${it.inn.ifBlank{"не заполнен"}}\n${if(it.environment=="sandbox")"ТЕСТОВЫЙ контур" else "РЕАЛЬНЫЙ ЧЗ"}\nGTIN набора: ${it.template.setGtin.ifBlank{"не заполнен"}} · ${it.template.expected.values.sum()} шт"}?:"Выберите профиль"
        b.tvWorkProfile.text=p?.let{"${it.title}\nИНН ${it.inn} · ${if(it.environment=="sandbox")"ТЕСТОВЫЙ контур" else "РЕАЛЬНЫЙ ЧЗ"}\nПрофиль зафиксирован до выхода из сборки"}?:""
        val session=SessionAccounting.active(snapshot)
        b.tvWorkSession.text=when{
            session!=null->"Текущая сессия: ${QueueViews.date(session.startedAtMs)} · ${session.profile.title}"
            j!=null->"Незавершённый набор из «${SessionAccounting.LEGACY_TITLE}». Завершите его, затем начните новую сессию."
            else->"Сессия ещё не начата. Старые наборы находятся в истории «${SessionAccounting.LEGACY_TITLE}»."
        }
        b.btnBeginSession.visibility=if(p!=null && session==null)View.VISIBLE else View.GONE
        b.btnBeginSession.isEnabled=p!=null&&j==null&&!halted&&!maintenance
        b.btnBackProfiles.isEnabled=!maintenance
        b.btnFlow.text=if(work.streaming)"ПАУЗА потока" else "СТАРТ потока"
        b.btnFlow.isEnabled=p!=null&&sessionReady&&!halted&&!maintenance&&!pairMode&&dialogDepth==0
        b.btnScan.isEnabled=p!=null&&sessionReady&&!halted&&!maintenance&&!pairMode&&dialogDepth==0
        b.btnCameraScan.isEnabled = b.btnScan.isEnabled
        b.tvFlowState.text=when {work.streaming->"ПОТОК: подносите коды по очереди. После пачек — код следующего набора."; p!=null->"Поток на паузе. Нажмите СТАРТ один раз для всей серии наборов.";else->""}
        b.btnResetCurrentSet.isEnabled=j!=null&&!halted&&!maintenance
        b.root.keepScreenOn=work.streaming

        listOf<View>(b.etProfileTitle,b.etInn,b.spinnerEnvironment,b.etSetGtin,b.compositionEditor,b.btnScanSetGtin,b.btnCameraSetGtin,b.btnAddCompositionRow,b.btnSaveProfile).forEach{it.isEnabled=!locked}
        b.spinnerProfiles.isEnabled=!locked&&!editorOpen
        b.btnDeleteProfile.isEnabled=!locked&&!editorOpen&&selected in profiles.indices
        b.btnConnectPc.isEnabled=!checkingPcConnection
        val currentPc=if(pc.url.isBlank())"ПК не подключён" else "ПК: ${pc.url}"
        b.tvConnection.text=pcConnectionFeedback?.let { "$currentPc\n$it" } ?: currentPc
        b.tvScanState.text=if(halted)"ОСТАНОВЛЕНО: ошибка сохранения" else if(pairMode)"Сканируйте QR подключения ПК" else if(!sessionReady)"Сначала начните новую сессию" else if(j==null)"Сканируйте DataMatrix НАБОРА" else "Сканируйте пачки: ${j.children.size} / ${j.template.expected.values.sum()}"
        b.tvCurrentSet.text=j?.let{"Набор: ${it.setCode}\nИНН ${it.inn} · ${it.environment}"}?:"Текущий набор не открыт"
        b.tvProgress.text=j?.template?.expected?.entries?.joinToString("\n"){(g,n)->"$g: ${j.children.count{it.substring(2,16)==g}} / $n"}?:"Проверьте шаблон перед сборкой"
        renderQueueViews()
        b.btnSendDraft.isEnabled=(!networkBusy||readingPcStatuses)&&pendingPcTransfer==null&&!halted&&!maintenance
        b.btnRefresh.isEnabled=!networkBusy&&!halted&&!maintenance
    }
    private fun attempt(block:()->Unit){try{block()}catch(e:Exception){if(e is ProfileStorageException)storageFailure(e);toast(e.message?:"Ошибка");log(e.message?:"Ошибка")}}

    private fun readyForUpdate() = !halted && !maintenance && !editorOpen && !networkBusy && snapshot.current == null

    private fun checkAndroidUpdate() {
        if (updateBusy) return
        if (!AndroidUpdates.supported(packageName)) {
            toast("Для этой сборки нет обновлений на GitHub.")
            return
        }
        if (!readyForUpdate()) {
            toast("Завершите сборку набора и дождитесь ответа ПК.")
            return
        }
        pauseFlow()
        scope.launch {
            val release = updateTask("Проверяю выпуски на GitHub…") {
                AndroidUpdates.check(BuildConfig.VERSION_NAME, packageName)
            } ?: return@launch
            if (!foreground) return@launch
            val update = release.getOrNull()
            if (update == null) {
                toast("Установлена актуальная версия.")
                return@launch
            }
            guardDialog().setTitle("Доступна версия " + update.version)
                .setMessage("Приложение скачает APK, проверит подпись и создаст резервную копию. Установку подтвердит Android.")
                .setNegativeButton("Позже", null)
                .setPositiveButton("Скачать и установить") { _, _ -> downloadUpdate(update) }
                .show()
        }
    }

    private fun downloadUpdate(release: AndroidRelease) {
        if (updateBusy || !readyForUpdate()) return
        val context = applicationContext
        scope.launch {
            val update = updateTask("Скачиваю и проверяю APK…") {
                AndroidUpdates.download(context, release)
            }?.getOrNull() ?: return@launch
            if (!foreground || !readyForUpdate()) {
                update.file.delete()
                toast("Сначала завершите набор, затем повторите обновление.")
                return@launch
            }
            attempt { installVerifiedUpdate(update) }
        }
    }

    private suspend fun <T> updateTask(status: String, action: () -> T): Result<T>? {
        updateBusy = true
        render()
        toast(status)
        return try {
            Result.success(withContext(Dispatchers.IO) { action() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            toast(e.message ?: "Не удалось получить обновление.")
            null
        } finally {
            updateBusy = false
            render()
        }
    }

    private fun canInstallFromApp() = Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()

    private fun installVerifiedUpdate(update: VerifiedUpdate) {
        check(readyForUpdate() && update.file.isFile) { "Завершите набор и повторите обновление." }
        pauseFlow()
        if (!canInstallFromApp()) {
            pendingUpdate = update
            toast("Разрешите Android установку из этого приложения и вернитесь назад.")
            updateSourceSettings.launch(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                android.net.Uri.parse("package:$packageName")))
            return
        }
        exportCompleteBackup(java.util.UUID.randomUUID().toString())
        val uri = FileProvider.getUriForFile(this, "$packageName.provider", update.file)
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }
    private fun toast(message:String){activeToast?.cancel();activeToast=Toast.makeText(this,message,Toast.LENGTH_LONG);activeToast?.show()}
    private fun log(message:String){
        val entry="[${SimpleDateFormat("HH:mm:ss",Locale.ROOT).format(Date())}] $message\n"
        try{if(logFile.length()>1_000_000)logFile.writeText("");logFile.appendText(entry)}catch(e:Exception){}
        b.tvLog.text=(entry+b.tvLog.text.toString()).take(16000)
    }
    private fun share(file:File,mime:String){attempt{
        require(file.exists()){"Файл пока не создан"}
        val uri=FileProvider.getUriForFile(this,"$packageName.provider",file)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply{type=mime;putExtra(Intent.EXTRA_STREAM,uri);addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)},"Передать файл себе"))
    }}
    private fun readBackup(uri:android.net.Uri):String {
        val bytes=contentResolver.openInputStream(uri)?.use{stream->
            val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
            while(true){val n=stream.read(buffer);if(n<0)break;require(out.size()+n<=BackupJson.MAX_BYTES){"Резервная копия слишком велика"};out.write(buffer,0,n)}
            out.toByteArray()
        }?:throw IllegalArgumentException("Не удалось открыть резервную копию")
        val decoder=Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }

    private fun readStaged(file:File):String {
        require(file.isFile && file.length()<=BackupJson.MAX_BYTES) { "Файл переноса отсутствует или слишком велик: ${file.name}" }
        val bytes=file.inputStream().use{stream->
            val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
            while(true){val n=stream.read(buffer);if(n<0)break;require(out.size()+n<=BackupJson.MAX_BYTES){"Файл переноса слишком велик"};out.write(buffer,0,n)}
            out.toByteArray()
        }
        return Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }
    private fun handleBackupRequest(request:Intent?) {
        if(request?.getBooleanExtra("chz_export_backup",false)!=true)return
        request.removeExtra("chz_export_backup")
        attempt{
            val requestId=request.getStringExtra("chz_backup_request") ?: java.util.UUID.randomUUID().toString()
            request.removeExtra("chz_backup_request")
            showBackupDialog(requestId)
        }
    }
    private fun showBackupDialog(requestId:String=java.util.UUID.randomUUID().toString()) {attempt{
        require(requestId.length<=64 && requestId.matches(Regex("[A-Za-z0-9-]+"))){"Неверный идентификатор запроса резервной копии"}
        check(!halted && !networkBusy && !editorOpen && dialogDepth==0){"Сначала сохраните или закройте редактор и дождитесь завершения связи с ПК"}
        guardDialog().setTitle("Сохранить резервную копию?")
            .setMessage("Будут сохранены все профили, составы и очередь, включая незавершённый набор и статусы отправки. Ключ подключения к ПК и КЭП исключены. Сканирование останется на паузе.")
            .setNegativeButton("Отмена",null).setPositiveButton("Сохранить копию"){_,_->attempt{exportCompleteBackup(requestId)}}.show()
    }}
    private fun exportCompleteBackup(requestId:String) {
        check(!halted && !networkBusy && !editorOpen){"Дождитесь завершения связи с ПК и закройте редактор"}
        val savedProfiles=readStoredProfiles();val savedQueue=readStoredQueue()
        val profilesJson=ProfileBackup.encode(savedProfiles);val queueJson=QueueBackup.encode(savedQueue)
        val dir=File(checkNotNull(getExternalFilesDir(null)){"Недоступна папка копии"},"backup")
        check(dir.isDirectory || dir.mkdirs()){"Не удалось создать папку копии"}
        fun write(file:File,value:String) {
            val atomic=AtomicFile(file);val stream=atomic.startWrite()
            try{stream.write(value.toByteArray(Charsets.UTF_8));atomic.finishWrite(stream)}
            catch(e:Exception){atomic.failWrite(stream);throw e}
            require(String(atomic.readFully(),Charsets.UTF_8)==value){"Не удалось проверить сохранённую копию"}
        }
        val profilesFile=File(dir,"chz-profiles-backup.json");val queueFile=File(dir,"chz-queue-backup.json")
        write(profilesFile,profilesJson);write(queueFile,queueJson)
        require(readStoredProfiles()==savedProfiles && readStoredQueue()==savedQueue){"Данные изменились во время экспорта; сохраните копию ещё раз"}
        val result=CompleteBackup.verifiedResult(savedProfiles,savedQueue,readStaged(profilesFile),readStaged(queueFile),requestId)
        write(File(dir,"backup-result.json"),result)
        log("Копия профилей и очереди сохранена и проверена. Профилей: ${savedProfiles.profiles.size}; готовых наборов: ${savedQueue.jobs.size}.")
        toast("Резервная копия сохранена и проверена. Можно скопировать её на ПК.")
    }
    private fun handleStagedMigration(request:Intent?) {
        if(request?.getBooleanExtra("chz_import_staged",false)!=true)return
        request.removeExtra("chz_import_staged") // Rotation must not open a second confirmation.
        attempt{
            check(!halted && work.profile==null && !networkBusy && !editorOpen && dialogDepth==0) { "Перенос заблокирован во время рабочей сессии или редактирования. Сначала выйдите к профилям" }
            pauseFlow()
            val external=checkNotNull(getExternalFilesDir(null)){"Недоступна папка переноса"}
            val dir=File(external,"migration")
            val profilesFile=readStaged(File(dir,"profiles-transfer.json"))
            val queueFile=readStaged(File(dir,"queue-transfer.json"))
            val source=StagedMigration.read(profilesFile,queueFile)
            val plan=StagedMigration.prepare(ProfileData(profiles.toList(),selected),readStoredQueue(),source)
            guardDialog().setTitle("Перенести сохранённые данные?")
                .setMessage("Профилей: ${plan.source.profiles.size}; готовых наборов: ${plan.queue.jobs.size}; незавершённый: ${if(plan.queue.current!=null)"есть" else "нет"}.\nСуществующие профили сохранятся. Статусы отправки и состав очереди будут проверены. Подключение к ПК не переносится.")
                .setNegativeButton("Отмена",null).setPositiveButton("Перенести"){_,_->attempt{
                    check(!halted && work.profile==null && !networkBusy && !editorOpen) { "Перенос заблокирован во время работы или редактирования" }
                    // Re-read both sources and destination: files may have changed while the dialog was open.
                    val currentProfiles=readStaged(File(dir,"profiles-transfer.json"))
                    val currentQueue=readStaged(File(dir,"queue-transfer.json"))
                    val checkedSources=StagedMigration.read(currentProfiles,currentQueue)
                    val latest=StagedMigration.prepare(readStoredProfiles(),readStoredQueue(),checkedSources)
                    require(latest.profilesHash==plan.profilesHash && latest.queueHash==plan.queueHash) { "Исходные копии изменились; запустите перенос заново" }
                    val merged=profileStore.repository.importBackup(currentProfiles)
                    val savedBefore=readStoredQueue()
                    if(savedBefore!=latest.queue){
                        try{snapshot=store.importEmpty(currentQueue)}catch(e:Exception){storageFailure(e);return@attempt}
                    }else snapshot=savedBefore
                    val savedProfiles=readStoredProfiles()
                    val savedQueue=readStoredQueue()
                    val verified=try{StagedMigration.verifiedResult(latest.copy(merge=merged),savedProfiles,savedQueue)}
                        catch(e:Exception){storageFailure(e);return@attempt}
                    val result=AtomicFile(File(dir,"migration-result.json"))
                    try {
                        val stream=result.startWrite()
                        try{stream.write(verified.toByteArray(Charsets.UTF_8));result.finishWrite(stream)}
                        catch(e:Exception){result.failWrite(stream);throw e}
                        require(String(result.readFully(),Charsets.UTF_8)==verified){"Подтверждение переноса не сохранено"}
                    } catch(e:Exception){storageFailure(e);return@attempt}
                    profiles.clear();profiles.addAll(savedProfiles.profiles);selected=savedProfiles.selectedIndex
                    snapshot=savedQueue;profileSpinner();restoreWork();render()
                    log("Автоматический перенос проверен. Профилей: ${latest.source.profiles.size}; готовых наборов: ${latest.queue.jobs.size}. Статусы отправки сохранены.")
                    toast("Перенос подтверждён. Старую программу не удаляйте. Работайте в одной выбранной версии.")
                }}.show()
        }
    }

    private fun saveProfile(p:OrganizationProfile){
        val next=ProfileEditing.saved(profiles,editingIndex,p)
        profileStore.repository.save(next)
        profiles.clear();profiles.addAll(next.profiles);selected=next.selectedIndex;profileSpinner()
    }
    private fun openProfileEditor(profile:OrganizationProfile,index:Int?) {
        check(work.profile==null && snapshot.current==null && !halted){"Профиль заблокирован на время работы"}
        pauseFlow();editorScanTarget=null;editingIndex=index;editorOpen=true
        applyProfile(profile);render();b.etProfileTitle.requestFocus();b.etProfileTitle.selectAll()
        b.profilePage.post{b.profilePage.smoothScrollTo(0,b.profileEditor.top)}
    }
    private fun closeProfileEditor() {
        editorOpen=false;editingIndex=null;editorScanTarget=null;stopSoftwareScanTrigger();hideKeyboard()
        applyProfile(profiles[selected]);render()
    }
    private fun selectEditorTarget(field:GtinInput,label:String) {
        if(!editorOpen || work.profile!=null)return
        editorScanTarget=field;b.tvEditorScanTarget.text="Сканирование: $label. Сохранится только GTIN."
    }
    private fun startEditorScan(field:GtinInput,label:String) {
        if(!editorOpen || work.profile!=null || halted || dialogDepth>0)return
        selectEditorTarget(field,label);field.requestFocus();field.selectAll();hideKeyboard();startSoftwareScanTrigger()
    }

    private fun requestProfileCamera(field: GtinInput, label: String) {
        if (!editorOpen || halted || maintenance || dialogDepth > 0 || cameraDialog != null) return
        profileCameraTarget = field to label
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openProfileCamera()
        } else {
            profileCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun openProfileCamera() {
        val (field, label) = profileCameraTarget ?: return
        profileCameraTarget = null
        if (!foreground || !editorOpen || halted || maintenance || cameraDialog != null || !field.isAttachedToWindow) return
        selectEditorTarget(field, label)
        hideKeyboard()
        stopSoftwareScanTrigger()
        val plan = CameraSession(Template(), "production", null, null, null, emptyList())
        cameraDialog = CameraScanDialog(this, plan, null,
            reservedCodes = { emptySet() }, onCheckFirstProfile = { false },
            onOpened = {}, onPacksAccepted = {}, onTestAssembled = {},
            onSave = { _, _, _ -> Result.failure(IllegalStateException("Открыто считывание GTIN")) },
            onDismiss = { cameraDialog = null; if (!isDestroyed && !isFinishing) render() },
            onProfileGtin = { gtin ->
                if (editorOpen && field.isAttachedToWindow) {
                    field.scan(gtin)
                    b.tvEditorScanTarget.text = "$label считан камерой."
                }
                cameraDialog?.dismiss()
            }
        ).also { it.show() }
    }
    private fun restoreWork(){
        if(halted)return
        val saved=runCatching{gson.fromJson(prefs.getString("work_session_profile",null),OrganizationProfile::class.java)}.getOrNull()
        val current=snapshot.current
        val candidate=SessionAccounting.active(snapshot)?.profile ?: if(snapshot.sessions!=null)null else if(current!=null){
            val match=profiles.firstOrNull{WorkSession.matches(it,current)}
            WorkSession.fromJob(current,match?.title ?: saved?.takeIf{WorkSession.matches(it,current)}?.title ?: "Незавершённый набор")
        }else saved
        if(candidate!=null){
            try{work.enter(candidate,current);log("Рабочий профиль восстановлен. Поток на паузе.")}
            catch(e:Exception){if(current!=null)storageFailure(e) else log("Рабочая сессия не восстановлена: ${e.message}")}
        }
    }
    private fun requestProfilePage(){
        pauseFlow();pairMode=false
        if(maintenance){toast("Сначала завершите проверку обновления");return}
        if(snapshot.current!=null){
            guardDialog().setTitle("Набор ещё не закончен")
                .setMessage("Переключение профиля заблокировано. Завершите сборку или отдельно сбросьте незавершённый набор. Его состав сохранён.")
                .setPositiveButton("Продолжить сборку",null).show();return
        }
        guardDialog().setTitle("Выйти к выбору профиля?")
            .setMessage("Текущая сессия завершится. Готовые наборы останутся в очереди и истории со своим ИНН и составом. На следующем экране можно выбрать другой профиль и начать новую сессию.")
            .setNegativeButton("Остаться",null).setPositiveButton("К профилям"){_,_->attempt{
                val next=SessionAccounting.finish(snapshot,System.currentTimeMillis())
                if(next!=snapshot){if(!persist(next))return@attempt;snapshot=next}
                val cacheRemoved=prefs.edit().remove("work_session_profile").commit()
                check(cacheRemoved || snapshot.sessions!=null){"Не удалось сохранить выход из профиля"}
                if(!cacheRemoved)log("Сессия завершена в очереди; отдельный кэш профиля будет проигнорирован при запуске.")
                work.leave(snapshot.current);clearScanInput();applyProfile(profiles[selected]);render();b.profilePage.scrollTo(0,0)
            }}.show()
    }
    private fun guardDialog(onDismiss:()->Unit={}):AlertDialog.Builder{
        pauseFlow();dialogDepth++
        return AlertDialog.Builder(this).setOnDismissListener{dialogDepth=(dialogDepth-1).coerceAtLeast(0);onDismiss();render()}
    }
    private fun canReceive()=work.canReceive(foreground,halted,dialogDepth>0)&&!pairMode&&!maintenance&&cameraDialog==null&&SessionAccounting.ready(snapshot)
    private fun canFlow()=work.canTrigger(foreground,halted,dialogDepth>0)&&!pairMode&&!maintenance&&cameraDialog==null&&SessionAccounting.ready(snapshot)
    private fun startFlow(){
        check(canReceive()){ "Сначала войдите в рабочий экран и закройте диалог" }
        clearScanInput();b.etScanInput.requestFocus();hideKeyboard()
        work.start();scheduleScan(0);render();log("Поток запущен. Коды следующих наборов принимаются без повторного СТАРТ.")
    }
    private fun pauseFlow(){
        work.pause();mainHandler.removeCallbacks(scanPulse);mainHandler.removeCallbacks(restartScan)
        stopSoftwareScanTrigger()
        if(::b.isInitialized)render()
    }
    private fun scheduleScan(delay:Long){
        mainHandler.removeCallbacks(scanPulse);mainHandler.removeCallbacks(restartScan)
        if(canFlow())mainHandler.postDelayed(scanPulse,delay)
    }
    private fun clearScanInput(){
        mainHandler.removeCallbacks(keyboardScan)
        keyboardSuppressed=true
        try{b.etScanInput.setText("")}finally{keyboardSuppressed=false}
    }
    private fun consumeKeyboardScan(){
        val raw=b.etScanInput.text.toString();clearScanInput()
        if(raw.isNotBlank())scan(raw)
    }
    private fun hideKeyboard(){
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(b.root.windowToken,0)
    }

    private fun workKeyboardCanHide() = ::b.isInitialized && work.profile!=null && !editorOpen &&
        dialogDepth==0 && hasWindowFocus()

    private fun hideWorkKeyboard(){
        if(!workKeyboardCanHide())return
        if(ViewCompat.getRootWindowInsets(b.root)?.isVisible(WindowInsetsCompat.Type.ime())==true){
            WindowCompat.getInsetsController(window,b.root).hide(WindowInsetsCompat.Type.ime())
        }
        hideKeyboard()
    }

    private fun startSoftwareScanTrigger() {
        val scanTriggerIntent = Intent("com.android.server.scannerservice.m3plugin.start")
        sendBroadcast(scanTriggerIntent)

        val altScanTrigger = Intent("android.intent.action.M3SCANNER_BUTTON_DOWN")
        sendBroadcast(altScanTrigger)
    }

    private fun stopSoftwareScanTrigger() {
        val scanStopIntent = Intent("com.android.server.scannerservice.m3plugin.stop")
        sendBroadcast(scanStopIntent)

        val altScanStop = Intent("android.intent.action.M3SCANNER_BUTTON_UP")
        sendBroadcast(altScanStop)
    }


}
