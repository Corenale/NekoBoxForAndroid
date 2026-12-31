package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ui.compose.*

class MultiPathFragment : ToolbarFragment() {
    private val page = mutableStateOf("home")

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): ComposeView {
        DataStore.initGlobal()
        page.value = savedInstanceState?.getString("page") ?: page.value
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                NekoComposeTheme {
                    MultiPathScreen(page.value, { page.value = it },
                        { (activity as? MainActivity)?.connection?.service },
                        { (activity as? MainActivity)?.openDrawer() })
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("page", page.value)
    }

    override fun onBackPressed(): Boolean {
        if (page.value == "home") return false
        page.value = "home"
        return true
    }
}
