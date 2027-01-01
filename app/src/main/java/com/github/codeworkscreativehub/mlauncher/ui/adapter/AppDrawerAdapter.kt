/**
 * Prepare the data for the app drawer, which is the list of all the installed applications.
 */

package com.github.codeworkscreativehub.mlauncher.ui.adapter

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.drawable.Drawable
import android.os.UserHandle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Filter
import android.widget.Filterable
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.biometric.BiometricPrompt
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.github.codeworkscreativehub.common.AppLogger
import com.github.codeworkscreativehub.common.getLocalizedString
import com.github.codeworkscreativehub.common.isSystemApp
import com.github.codeworkscreativehub.common.showKeyboard
import com.github.codeworkscreativehub.fuzzywuzzy.FuzzyFinder
import com.github.codeworkscreativehub.fuzzywuzzy.FuzzyFinder.filterItems
import com.github.codeworkscreativehub.mlauncher.R
import com.github.codeworkscreativehub.mlauncher.data.AppListItem
import com.github.codeworkscreativehub.mlauncher.data.Constants
import com.github.codeworkscreativehub.mlauncher.data.Constants.AppDrawerFlag
import com.github.codeworkscreativehub.mlauncher.data.Prefs
import com.github.codeworkscreativehub.mlauncher.databinding.AdapterAppDrawerBinding
import com.github.codeworkscreativehub.mlauncher.databinding.AdapterAppDrawerPanelsBinding
import com.github.codeworkscreativehub.mlauncher.helper.IconCacheTarget
import com.github.codeworkscreativehub.mlauncher.helper.IconPackHelper.getSafeAppIcon
import com.github.codeworkscreativehub.mlauncher.helper.ShortcutHelper
import com.github.codeworkscreativehub.mlauncher.helper.dp2px
import com.github.codeworkscreativehub.mlauncher.helper.emptyString
import com.github.codeworkscreativehub.mlauncher.helper.getSystemIcons
import com.github.codeworkscreativehub.mlauncher.helper.utils.BiometricHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class AppDrawerAdapter(
    private val context: Context,
    private val fragment: Fragment,
    internal var flag: AppDrawerFlag,
    private val gravity: Int,
    private val appClickListener: (AppListItem) -> Unit,
    private val appDeleteListener: (AppListItem) -> Unit,
    private val appRenameListener: (String, String) -> Unit,
    private val appTagListener: (String, String, UserHandle) -> Unit,
    private val appHideListener: (AppDrawerFlag, AppListItem) -> Unit,
    private val appInfoListener: (AppListItem) -> Unit
) : RecyclerView.Adapter<AppDrawerAdapter.ViewHolder>(), Filterable {

    private lateinit var prefs: Prefs
    private var appFilter = createAppFilter()
    private var openedContextMenuPosition = RecyclerView.NO_POSITION

    // Settings key of the entry whose rename panel is open. Tracked by key (not position) so the
    // panel survives rebinds caused by the IME resizing the list.
    private var renamingKey: String? = null
    private var originalSoftInputMode: Int? = null
        set(value) {
            if (field == value) return
            field = value
            // While renaming, pan the window instead of resizing it when the keyboard opens. A resize
            // makes the list relayout and drop focus from the rename field; panning leaves the list alone.
            // The original mode is saved and restored, so the manifest's setting is kept.
            val window = fragment.activity?.window ?: return
            if (value != null) {
                if (originalSoftInputMode == null) originalSoftInputMode = window.attributes.softInputMode
                window.setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or
                            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
                )
            } else {
                originalSoftInputMode?.let { window.setSoftInputMode(it) }
            }
        }

    // Entry for which the keyboard has already been re-shown after the list rebound. Limited to once per
    // rename session so a resize-triggered focus loss can't cause a show/hide loop.
    private var renameAutoFocusKey: String? = null
    var appsList: MutableList<AppListItem> = mutableListOf()
    var appFilteredList: MutableList<AppListItem> = mutableListOf()
    private lateinit var binding: AdapterAppDrawerBinding
    private val biometricHelper by lazy { BiometricHelper(fragment.requireActivity()) }

    // Add icon cache
    private val iconCache = ConcurrentHashMap<String, Drawable>()
    private val iconLoadingScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var isBangSearch = false

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        binding = AdapterAppDrawerBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        if (!::prefs.isInitialized) prefs = Prefs(parent.context)
        val fontColor = prefs.appColor
        binding.appTitle.setTextColor(fontColor)

        binding.appTitle.textSize = prefs.appSize.toFloat()
        val padding: Int = prefs.textPaddingSize
        binding.appTitle.setPadding(0, padding, 0, padding)
        return ViewHolder(binding)
    }

    fun getItemAt(position: Int): AppListItem? {
        return if (position in appsList.indices) appsList[position] else null
    }

    @SuppressLint("RecyclerView")
    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        if (appFilteredList.isEmpty() || position !in appFilteredList.indices) {
            AppLogger.d("AppListDebug", "⚠️ onBindViewHolder called but appFilteredList is empty or position out of bounds")
            return
        }

        val appModel = appFilteredList[holder.absoluteAdapterPosition]
        AppLogger.d("AppListDebug", "🔧 Binding position=$position, label=${appModel.activityLabel}, package=${appModel.activityPackage}")

        // Pass icon cache and loading scope to bind
        holder.bind(flag, gravity, appModel, appClickListener, appInfoListener, appDeleteListener, iconCache, iconLoadingScope, prefs)

        autoLaunch(position)
    }

    private fun setPanelActions(holder: ViewHolder, panels: AdapterAppDrawerPanelsBinding, appModel: AppListItem) {
        panels.appHide.setOnClickListener {
            AppLogger.d("AppListDebug", "❌ Hide clicked for ${appModel.activityLabel} (${appModel.activityPackage})")

            appFilteredList.removeAt(holder.absoluteAdapterPosition)
            appsList.remove(appModel)
            notifyItemRemoved(holder.absoluteAdapterPosition)

            AppLogger.d("AppListDebug", "📤 notifyItemRemoved at ${holder.absoluteAdapterPosition}")
            appHideListener(flag, appModel)
        }

        panels.appLock.setOnClickListener {
            val appName = appModel.settingsKey
            val currentLockedApps = prefs.lockedApps

            if (currentLockedApps.contains(appName)) {
                biometricHelper.startBiometricAuth(appModel, object : BiometricHelper.CallbackApp {
                    override fun onAuthenticationSucceeded(appListItem: AppListItem) {
                        AppLogger.d("AppListDebug", "🔓 Auth succeeded for $appName - unlocking")
                        panels.appLock.setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.padlock_off, 0, 0)
                        panels.appLock.text = getLocalizedString(R.string.lock)
                        currentLockedApps.remove(appName)
                        prefs.lockedApps = currentLockedApps
                        AppLogger.d("AppListDebug", "🔐 Updated lockedApps: $currentLockedApps")
                    }

                    override fun onAuthenticationFailed() {
                        AppLogger.e("Authentication", getLocalizedString(R.string.text_authentication_failed))
                    }

                    override fun onAuthenticationError(errorCode: Int, errorMessage: CharSequence?) {
                        val msg = when (errorCode) {
                            BiometricPrompt.ERROR_USER_CANCELED -> getLocalizedString(R.string.text_authentication_cancel)
                            else -> getLocalizedString(R.string.text_authentication_error).format(errorMessage, errorCode)
                        }
                        AppLogger.e("Authentication", msg)
                    }
                })
            } else {
                AppLogger.d("AppListDebug", "🔒 Locking $appName")
                panels.appLock.setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.padlock, 0, 0)
                panels.appLock.text = getLocalizedString(R.string.unlock)
                currentLockedApps.add(appName)
            }

            // Update the lockedApps value (save the updated set back to prefs)
            prefs.lockedApps = currentLockedApps
            AppLogger.d("lockedApps", prefs.lockedApps.toString())
        }

        panels.appSaveRename.setOnClickListener {
            renamingKey = null
            val currentText = panels.appRenameEdit.text.toString().trim()

            when {
                currentText.isEmpty() -> { // Reset state
                    AppLogger.d("AppListDebug", "✏️ Resetting ${appModel.activityPackage} to default")
                    appRenameListener(appModel.settingsKey, emptyString()) // empty string = default
                }

                currentText != prefs.getAppAlias(appModel.settingsKey) -> { // Rename state
                    AppLogger.d("AppListDebug", "✏️ Renaming ${appModel.settingsKey} to $currentText")
                    appRenameListener(appModel.settingsKey, currentText)
                }
            }

            notifyItemChanged(holder.absoluteAdapterPosition)
            AppLogger.d("AppListDebug", "🔁 notifyItemChanged at ${holder.absoluteAdapterPosition}")
        }

        panels.appSaveCancel.setOnClickListener {
            renamingKey = null
            AppLogger.d("AppListDebug", "✏️ Cancel rename for ${appModel.activityPackage}")

            notifyItemChanged(holder.absoluteAdapterPosition)
            AppLogger.d("AppListDebug", "🔁 notifyItemChanged at ${holder.absoluteAdapterPosition}")
        }

        panels.appSaveTag.setOnClickListener {
            val name = panels.appTagEdit.text.toString().trim()
            AppLogger.d("AppListDebug", "✏️ Tagging ${appModel.activityPackage} to $name")
            appModel.customTag = name
            notifyItemChanged(holder.absoluteAdapterPosition)
            AppLogger.d("AppListDebug", "🔁 notifyItemChanged at ${holder.absoluteAdapterPosition}")
            appTagListener(appModel.settingsKey, appModel.customTag, appModel.user)
        }
    }

    override fun getItemCount(): Int = appFilteredList.size

    override fun getFilter(): Filter = this.appFilter

    private fun createAppFilter(): Filter {
        return object : Filter() {
            override fun performFiltering(charSearch: CharSequence?): FilterResults {
                val searchChars = charSearch.toString().trim().lowercase()
                val isTagSearch = searchChars.startsWith("#")
                val query = if (isTagSearch) searchChars.substringAfter("#") else searchChars

                val filtered = filterItems(
                    itemsList = appsList,
                    query = query,
                    prefs = Prefs(context),
                    scoreProvider = { app, q ->
                        if (isTagSearch) FuzzyFinder.scoreString(app.tag, q, Constants.MAX_FILTER_STRENGTH)
                        else FuzzyFinder.scoreApp(context, app, q, Constants.MAX_FILTER_STRENGTH)
                    },
                    labelProvider = { app ->
                        if (isTagSearch) app.tag else prefs.getAppAlias(app.settingsKey)
                            .takeIf { it.isNotBlank() }
                            ?: app.activityLabel
                    },
                    loggerTag = "appScore"
                )

                return FilterResults().apply { values = filtered }
            }


            @SuppressLint("NotifyDataSetChanged")
            @Suppress("UNCHECKED_CAST")
            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                if (results?.values is MutableList<*>) {
                    appFilteredList = results.values as MutableList<AppListItem>
                    notifyDataSetChanged()
                } else {
                    return
                }
            }
        }
    }

    private fun autoLaunch(position: Int) {
        val lastMatch = itemCount == 1
        val openApp = flag == AppDrawerFlag.LaunchApp
        val autoOpenApp = prefs.autoOpenApp
        if (lastMatch && openApp && autoOpenApp) {
            try { // Automatically open the app when there's only one search result
                if (isBangSearch.not()) appClickListener(appFilteredList[position])
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun setAppList(appsList: MutableList<AppListItem>) {
        this.appsList = appsList
        this.appFilteredList = appsList
        notifyDataSetChanged()
    }

    fun launchFirstInList() {
        if (appFilteredList.isNotEmpty())
            appClickListener(appFilteredList[0])
    }

    fun getFirstInList(): String? {
        if (appFilteredList.isNotEmpty())
            return appFilteredList[0].activityLabel
        return null
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        // Optionally clear icon to avoid wrong icons on recycled views
        holder.clearIcon()
    }

    inner class ViewHolder(
        itemView: AdapterAppDrawerBinding
    ) : RecyclerView.ViewHolder(itemView.root) {
        private val appTitle: TextView = itemView.appTitle
        private val appTitleFrame: FrameLayout = itemView.appTitleFrame

        // The menu, rename and tag panels make up most of a row, and most rows never show them
        private var panels: AdapterAppDrawerPanelsBinding? = null

        // Settings key of the entry this row's rename EditText currently holds text for. Recycled rows can
        // still contain another entry's text, so typed text is only kept for the same entry.
        private var renameEditKey: String? = null

        @SuppressLint("RtlHardcoded", "NewApi")
        fun bind(
            flag: AppDrawerFlag,
            appLabelGravity: Int,
            appListItem: AppListItem,
            appClickListener: (AppListItem) -> Unit,
            appInfoListener: (AppListItem) -> Unit,
            appDeleteListener: (AppListItem) -> Unit,
            iconCache: ConcurrentHashMap<String, Drawable>,
            iconLoadingScope: CoroutineScope,
            prefs: Prefs
        ) = with(itemView) {

            val packageName = appListItem.activityPackage
            val settingsKey = appListItem.settingsKey

            // ----------------------------
            // 1️⃣ Optional panels (state-driven)
            if (absoluteAdapterPosition == openedContextMenuPosition || renamingKey == settingsKey) {
                showPanels(flag, appListItem, appInfoListener, appDeleteListener, prefs)
            } else {
                panels?.apply {
                    appHideLayout.isVisible = false
                    appRenameLayout.isVisible = false
                    appTagLayout.isVisible = false
                }
                renameEditKey = null
            }

            // ----------------------------
            // 5️⃣ App title
            appTitle.text = prefs.getAppAlias(settingsKey).takeIf { it.isNotBlank() } ?: appListItem.activityLabel
            val params = appTitle.layoutParams as FrameLayout.LayoutParams
            params.gravity = appLabelGravity
            appTitle.layoutParams = params
            val padding = dp2px(resources, 24)
            appTitle.updatePadding(left = padding, right = padding)

            // ----------------------------
            // 6️⃣ Icon loading off main thread
            val placeholderIcon = AppCompatResources.getDrawable(context, R.drawable.ic_default_app)
            val cachedIcon = iconCache[settingsKey]
            setAppTitleIcon(appTitle, cachedIcon ?: placeholderIcon, prefs)

            if (cachedIcon == null && packageName.isNotBlank() && prefs.iconPackAppList != Constants.IconPacks.Disabled) {
                // 1. Tag the view with the package name to prevent "wrong icon" bugs
                appTitle.tag = settingsKey

                iconLoadingScope.launch {
                    val icon = withContext(Dispatchers.IO) {
                        val shortcutIcon = if (appListItem.isShortcut) ShortcutHelper.getIcon(context, appListItem) else null
                        val nonNullDrawable: Drawable = shortcutIcon ?: getSafeAppIcon(
                            context = context,
                            packageName = packageName,
                            useIconPack = prefs.customIconPackAppList.isNotEmpty() &&
                                    prefs.iconPackAppList == Constants.IconPacks.Custom,
                            iconPackTarget = IconCacheTarget.APP_LIST
                        )
                        getSystemIcons(context, prefs, IconCacheTarget.APP_LIST, nonNullDrawable) ?: nonNullDrawable
                    }

                    // 2. Update cache (Ensure iconCache is thread-safe, e.g., ConcurrentHashMap)
                    iconCache[settingsKey] = icon

                    // 3. ONLY update the UI if the view is still intended for THIS package
                    // This prevents the wrong icon from appearing after scrolling
                    if (appTitle.tag == settingsKey) {
                        setAppTitleIcon(appTitle, icon, prefs)
                    }
                }
            }

            // ----------------------------
            // 7️⃣ Click listeners
            val sidebarContainer = (context as? Activity)?.findViewById<View>(R.id.sidebar_container)
            appTitleFrame.apply {
                setOnClickListener { appClickListener(appListItem) }
                setOnLongClickListener {
                    val openApp = flag == AppDrawerFlag.LaunchApp || flag == AppDrawerFlag.HiddenApps
                    if (openApp) {
                        try {
                            val deleteAlpha = if (!appListItem.isShortcut && context.isSystemApp(packageName)) 0.3f else 1f
                            val currentPos = absoluteAdapterPosition

                            // Close previously opened menu (and any rename panel)
                            renamingKey = null
                            if (openedContextMenuPosition != RecyclerView.NO_POSITION &&
                                openedContextMenuPosition != currentPos
                            ) {
                                notifyItemChanged(openedContextMenuPosition)
                            }

                            // Open this one
                            showPanels(flag, appListItem, appInfoListener, appDeleteListener, prefs).apply {
                                appDelete.alpha = deleteAlpha
                                appHideLayout.isVisible = true
                            }
                            sidebarContainer?.isVisible = false
                            openedContextMenuPosition = currentPos

                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                    true
                }
            }

            itemView.setOnClickListener {
                if (openedContextMenuPosition != RecyclerView.NO_POSITION &&
                    openedContextMenuPosition != absoluteAdapterPosition
                ) {
                    this@AppDrawerAdapter.closeOpenedMenu()
                }
            }
        }


        /** Adds the panels to this row if needed and sets them up for [appListItem]. */
        private fun showPanels(
            flag: AppDrawerFlag,
            appListItem: AppListItem,
            appInfoListener: (AppListItem) -> Unit,
            appDeleteListener: (AppListItem) -> Unit,
            prefs: Prefs
        ): AdapterAppDrawerPanelsBinding {
            val context = itemView.context
            val panels = panels
                ?: AdapterAppDrawerPanelsBinding.inflate(LayoutInflater.from(context), itemView as ViewGroup).also { panels = it }
            panels.apply {
                val contextMenuFlags = prefs.getMenuFlags("CONTEXT_MENU_FLAGS", "0011111")
                val settingsKey = appListItem.settingsKey

                appHideLayout.isVisible = absoluteAdapterPosition == openedContextMenuPosition
                appTagLayout.isVisible = false

                // Keep the rename panel open (and its typed text) across rebinds while it is being edited
                val isRenaming = renamingKey != null && renamingKey == settingsKey
                appRenameLayout.isVisible = isRenaming
                if (isRenaming) appHideLayout.isVisible = false

                // The list rebinds when the keyboard resizes it, which drops focus from the rename field.
                // Bring the keyboard back once so the user doesn't have to tap the field again.
                if (isRenaming && renameAutoFocusKey != settingsKey) {
                    renameAutoFocusKey = settingsKey
                    if (!appRenameEdit.hasFocus()) appRenameEdit.post { appRenameEdit.showKeyboard() }
                }

                // ----------------------------
                // 2️⃣ Precompute lock/pin/hide state
                val isLocked = prefs.lockedApps.contains(settingsKey)
                val isPinned = prefs.pinnedApps.contains(settingsKey)
                val isHidden = (flag == AppDrawerFlag.HiddenApps)

                // ----------------------------
                // 3️⃣ Setup lock/pin/hide buttons
                appLock.apply {
                    isVisible = contextMenuFlags[1]
                    setCompoundDrawablesWithIntrinsicBounds(
                        0,
                        if (isLocked) R.drawable.padlock else R.drawable.padlock_off,
                        0,
                        0
                    )
                    text = if (isLocked) getLocalizedString(R.string.unlock) else getLocalizedString(R.string.lock)
                }

                appPin.apply {
                    isVisible = contextMenuFlags[0]
                    setCompoundDrawablesWithIntrinsicBounds(
                        0,
                        if (isPinned) R.drawable.pin_off else R.drawable.pin,
                        0,
                        0
                    )
                    text = if (isPinned) getLocalizedString(R.string.unpin) else getLocalizedString(R.string.pin)
                }

                appHide.apply {
                    isVisible = contextMenuFlags[2]
                    setCompoundDrawablesWithIntrinsicBounds(
                        0,
                        if (isHidden) R.drawable.visibility else R.drawable.visibility_off,
                        0,
                        0
                    )
                    text = if (isHidden) getLocalizedString(R.string.show) else getLocalizedString(R.string.hide)
                }

                // ----------------------------
                // 4️⃣ Setup rename/tag layouts
                appRename.apply {
                    isVisible = contextMenuFlags[3]
                    setOnClickListener {
                        this@AppDrawerAdapter.renamingKey = settingsKey
                        this@AppDrawerAdapter.renameAutoFocusKey = null
                        appRenameEdit.hint = appListItem.activityLabel
                        appRenameLayout.isVisible = true
                        appHideLayout.isVisible = false
                        appRenameEdit.showKeyboard()
                        appRenameEdit.imeOptions = EditorInfo.IME_ACTION_DONE
                    }
                }

                appTag.apply {
                    isVisible = contextMenuFlags[4]
                    setOnClickListener {
                        appTagEdit.hint = appListItem.activityLabel
                        appTagLayout.isVisible = true
                        appHideLayout.isVisible = false
                        appTagEdit.showKeyboard()
                        appTagEdit.imeOptions = EditorInfo.IME_ACTION_DONE
                    }
                }

                appRenameEdit.apply {
                    // Keep typed text only if this row is still editing this same entry
                    if (!(isRenaming && renameEditKey == settingsKey)) {
                        val activityLabel = prefs.getAppAlias(settingsKey).takeIf { it.isNotBlank() }
                            ?: appListItem.activityLabel

                        text = Editable.Factory.getInstance().newEditable(activityLabel)
                    }
                    renameEditKey = settingsKey
                }

                appTagEdit.apply {
                    text = Editable.Factory.getInstance().newEditable(appListItem.customTag)
                    addTextChangedListener(object : TextWatcher {
                        override fun afterTextChanged(s: Editable) {}
                        override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                            appSaveTag.text = if (text.toString() == appListItem.customTag) getLocalizedString(R.string.cancel)
                            else getLocalizedString(R.string.tag)
                        }
                    })
                }

                appClose.setOnClickListener {
                    appHideLayout.isVisible = false
                    openedContextMenuPosition = RecyclerView.NO_POSITION

                    val sidebarContainer = (context as? Activity)
                        ?.findViewById<View>(R.id.sidebar_container)

                    sidebarContainer?.isVisible = prefs.showAZSidebar
                }

                appInfo.setOnClickListener { appInfoListener(appListItem) }
                appDelete.setOnClickListener { appDeleteListener(appListItem) }

                // ----------------------------
                // 8️⃣ Lock/Pin toggle actions
                appLock.setOnClickListener {
                    val updated = prefs.lockedApps.toMutableSet()
                    if (isLocked) updated.remove(settingsKey) else updated.add(settingsKey)
                    prefs.lockedApps = updated
                }
                appPin.setOnClickListener {
                    val updated = prefs.pinnedApps.toMutableSet()
                    if (isPinned) updated.remove(settingsKey) else updated.add(settingsKey)
                    prefs.pinnedApps = updated
                }
            }
            setPanelActions(this, panels, appListItem)
            return panels
        }

        // Helper to set icon on appTitle with correct size and alignment
        private fun setAppTitleIcon(appTitle: TextView, icon: Drawable?, prefs: Prefs) {
            if (icon == null || prefs.iconPackAppList == Constants.IconPacks.Disabled) {
                appTitle.setCompoundDrawables(null, null, null, null)
                return
            }
            val iconSize = (prefs.appSize * 1.4).toInt()
            val iconPadding = (iconSize / 1.2).toInt()
            icon.setBounds(
                0,
                0,
                ((iconSize * 1.6).toInt()),
                ((iconSize * 1.6).toInt())
            )
            when (prefs.drawerAlignment) {
                Constants.Gravity.Left -> {
                    appTitle.setCompoundDrawables(icon, null, null, null)
                    appTitle.compoundDrawablePadding = iconPadding
                }

                Constants.Gravity.Right -> {
                    appTitle.setCompoundDrawables(null, null, icon, null)
                    appTitle.compoundDrawablePadding = iconPadding
                }

                else -> appTitle.setCompoundDrawables(null, null, null, null)
            }
        }

        // Clear icon when view is recycled
        fun clearIcon() {
            appTitle.setCompoundDrawables(null, null, null, null)
        }
    }

    val isContextMenuOpen: Boolean
        get() = openedContextMenuPosition != RecyclerView.NO_POSITION

    fun closeOpenedMenu() {
        renamingKey = null
        if (openedContextMenuPosition != RecyclerView.NO_POSITION) {
            val oldPosition = openedContextMenuPosition
            openedContextMenuPosition = RecyclerView.NO_POSITION
            notifyItemChanged(oldPosition)
            // Redraw all visible items just in case
            notifyItemRangeChanged(0, itemCount)
        }
    }
}
