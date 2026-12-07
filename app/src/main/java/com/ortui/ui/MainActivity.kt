package com.ortui.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.ortui.OrtApp
import com.ortui.R
import com.ortui.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val app: OrtApp get() = application as OrtApp
    private var pendingPick = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }
        if (savedInstanceState == null) {
            binding.bottomNav.selectedItemId = R.id.nav_device
        }
        refreshEnginePill()
    }

    override fun onResume() {
        super.onResume()
        refreshEnginePill()
    }

    fun refreshEnginePill() {
        val ready = app.caps.engineReady
        binding.tvEnginePill.text = if (ready) "QEMU 就绪" else "引擎未安装"
        binding.tvEnginePill.setTextColor(
            getColor(if (ready) R.color.primary else R.color.text_dim)
        )
    }

    fun openImport(pick: Boolean) {
        pendingPick = pick
        if (binding.bottomNav.selectedItemId == R.id.nav_import) {
            showTab(R.id.nav_import)
        } else {
            binding.bottomNav.selectedItemId = R.id.nav_import
        }
    }

    fun openLibrary() {
        if (binding.bottomNav.selectedItemId == R.id.nav_library) {
            showTab(R.id.nav_library)
        } else {
            binding.bottomNav.selectedItemId = R.id.nav_library
        }
    }

    private fun showTab(id: Int) {
        val fragment: Fragment = when (id) {
            R.id.nav_library -> LibraryFragment()
            R.id.nav_import -> ImportFragment().also { fragment ->
                fragment.autoPick = pendingPick
                pendingPick = false
            }
            R.id.nav_support -> SupportFragment()
            else -> HomeFragment()
        }
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }
}
