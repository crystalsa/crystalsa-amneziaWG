/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.fragment

import android.content.Intent
import android.content.res.Resources
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ActionMode
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import org.amnezia.awg.databinding.ObservableKeyedRecyclerViewAdapter
import com.google.android.material.snackbar.Snackbar
import com.google.zxing.qrcode.QRCodeReader
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.activity.TunnelCreatorActivity
import org.amnezia.awg.databinding.ObservableKeyedRecyclerViewAdapter.RowConfigurationHandler
import org.amnezia.awg.databinding.TunnelListFragmentBinding
import org.amnezia.awg.databinding.TunnelListItemBinding
import org.amnezia.awg.model.ObservableTunnel
import org.amnezia.awg.util.ErrorMessages
import org.amnezia.awg.util.QrCodeFromFileScanner
import org.amnezia.awg.util.TunnelImporter
import org.amnezia.awg.widget.MultiselectableRelativeLayout
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch

/**
 * Fragment containing a list of known AmneziaWG tunnels. It allows creating and deleting tunnels.
 */
class TunnelListFragment : BaseFragment() {
    private val actionModeListener = ActionModeListener()
    private var actionMode: ActionMode? = null
    private var backPressedCallback: OnBackPressedCallback? = null
    private var binding: TunnelListFragmentBinding? = null
    private var dragHelperAttached = false
    private val tunnelFileImportResultLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { data ->
        if (data == null) return@registerForActivityResult
        val activity = activity ?: return@registerForActivityResult
        val contentResolver = activity.contentResolver ?: return@registerForActivityResult
        activity.lifecycleScope.launch {
            if (QrCodeFromFileScanner.validContentType(contentResolver, data)) {
                try {
                    val qrCodeFromFileScanner = QrCodeFromFileScanner(contentResolver, QRCodeReader())
                    val result = qrCodeFromFileScanner.scan(data)
                    TunnelImporter.importTunnel(parentFragmentManager, result.text) { showSnackbar(it) }
                } catch (e: Exception) {
                    val error = ErrorMessages[e]
                    val message = Application.get().resources.getString(R.string.import_error, error)
                    Log.e(TAG, message, e)
                    showSnackbar(message)
                }
            } else {
                TunnelImporter.importTunnel(contentResolver, data) { showSnackbar(it) }
            }
        }
    }

    private val qrImportResultLauncher = registerForActivityResult(ScanContract()) { result ->
        val qrCode = result.contents
        val activity = activity
        if (qrCode != null && activity != null) {
            activity.lifecycleScope.launch { TunnelImporter.importTunnel(parentFragmentManager, qrCode) { showSnackbar(it) } }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (savedInstanceState != null) {
            val checkedNames = savedInstanceState.getStringArrayList(CHECKED_ITEMS)
            if (!checkedNames.isNullOrEmpty()) {
                lifecycleScope.launch {
                    val tunnels = Application.getTunnelManager().getTunnels()
                    for (name in checkedNames)
                        tunnels[name]?.let { actionModeListener.setItemChecked(it, true) }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Traffic statistics are only displayed on this list.
        Application.getTunnelManager().onTunnelListStarted()
    }

    override fun onStop() {
        Application.getTunnelManager().onTunnelListStopped()
        super.onStop()
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        super.onCreateView(inflater, container, savedInstanceState)
        binding = TunnelListFragmentBinding.inflate(inflater, container, false)
        binding?.apply {
            childFragmentManager.setFragmentResultListener(AddTunnelsSheet.REQUEST_KEY_NEW_TUNNEL, viewLifecycleOwner) { _, bundle ->
                when (bundle.getString(AddTunnelsSheet.REQUEST_METHOD)) {
                    AddTunnelsSheet.REQUEST_CREATE -> {
                        startActivity(Intent(requireActivity(), TunnelCreatorActivity::class.java))
                    }

                    AddTunnelsSheet.REQUEST_IMPORT -> {
                        tunnelFileImportResultLauncher.launch("*/*")
                    }

                    AddTunnelsSheet.REQUEST_SCAN -> {
                        qrImportResultLauncher.launch(
                            ScanOptions()
                                .setOrientationLocked(false)
                                .setBeepEnabled(false)
                                .setPrompt(getString(R.string.qr_code_hint))
                        )
                    }
                }
            }
            createFab.setOnClickListener {
                if (childFragmentManager.findFragmentByTag("BOTTOM_SHEET") != null)
                    return@setOnClickListener
                AddTunnelsSheet().showNow(childFragmentManager, "BOTTOM_SHEET")
            }
            executePendingBindings()
        }
        backPressedCallback?.remove()
        backPressedCallback = requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { actionMode?.finish() }
        backPressedCallback?.isEnabled = false

        return binding?.root
    }

    override fun onDestroyView() {
        dragHelperAttached = false
        binding = null
        super.onDestroyView()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(CHECKED_ITEMS, actionModeListener.getCheckedItemNames())
    }

    override fun onSelectedTunnelChanged(oldTunnel: ObservableTunnel?, newTunnel: ObservableTunnel?) {
        binding ?: return
        lifecycleScope.launch {
            val tunnels = Application.getTunnelManager().getTunnels()
            if (newTunnel != null) viewForTunnel(newTunnel, tunnels)?.setSingleSelected(true)
            if (oldTunnel != null) viewForTunnel(oldTunnel, tunnels)?.setSingleSelected(false)
        }
    }

    private fun onTunnelDeletionFinished(deletedCount: Int, failedCount: Int, throwable: Throwable?) {
        val ctx = activity ?: Application.get()
        val message = when {
            throwable == null || failedCount == 0 ->
                ctx.resources.getQuantityString(R.plurals.delete_success, deletedCount, deletedCount)

            deletedCount == 0 -> {
                val error = ErrorMessages[throwable]
                Log.e(TAG, "Unable to delete $failedCount tunnel(s): $error", throwable)
                ctx.resources.getQuantityString(R.plurals.delete_error, failedCount, failedCount, error)
            }

            else -> {
                // Partial deletion: report how many actually went away.
                val error = ErrorMessages[throwable]
                Log.e(TAG, "Deleted $deletedCount tunnel(s), unable to delete $failedCount: $error", throwable)
                ctx.resources.getQuantityString(R.plurals.delete_success, deletedCount, deletedCount) +
                    ". " +
                    ctx.resources.getQuantityString(R.plurals.delete_error, failedCount, failedCount, error)
            }
        }
        showSnackbar(message)
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        binding ?: return
        binding!!.fragment = this
        lifecycleScope.launch { binding!!.tunnels = Application.getTunnelManager().getTunnels() }
        binding!!.rowConfigurationHandler = object : RowConfigurationHandler<TunnelListItemBinding, ObservableTunnel> {
            override fun onConfigureRow(binding: TunnelListItemBinding, item: ObservableTunnel, position: Int) {
                binding.fragment = this@TunnelListFragment
                binding.root.setOnClickListener {
                    if (actionMode == null) {
                        selectedTunnel = item
                    } else {
                        actionModeListener.toggleItemChecked(item)
                    }
                }
                binding.root.setOnLongClickListener {
                    if (actionMode != null) {
                        actionModeListener.toggleItemChecked(item)
                        true
                    } else {
                        // Let ItemTouchHelper start the drag reorder.
                        false
                    }
                }
                if (actionMode != null)
                    (binding.root as MultiselectableRelativeLayout).setMultiSelected(actionModeListener.checkedItems.contains(item))
                else
                    (binding.root as MultiselectableRelativeLayout).setSingleSelected(selectedTunnel == item)
            }
        }
        attachDragReorder()
    }

    /**
     * Long-press drag to reorder tunnels. The order is persisted by
     * TunnelManager on every move. Holding still without moving enters
     * multi-select (delete) instead, so both gestures keep working;
     * inside multi-select mode dragging is disabled.
     */
    private fun attachDragReorder() {
        if (dragHelperAttached) return
        val recycler = binding?.tunnelList ?: return
        dragHelperAttached = true
        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            private var dragStartPosition = RecyclerView.NO_POSITION
            private var dragMoved = false
            private var dragTunnel: ObservableTunnel? = null

            override fun isLongPressDragEnabled() = true
            override fun isItemViewSwipeEnabled() = false

            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                if (actionMode != null) return 0
                return makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION)
                    return false
                Application.getTunnelManager().moveTunnel(from, to)
                recyclerView.adapter?.notifyItemMoved(from, to)
                dragMoved = true
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) { }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    dragStartPosition = viewHolder.bindingAdapterPosition
                    dragMoved = false
                    dragTunnel = binding?.tunnels?.let {
                        if (dragStartPosition >= 0 && dragStartPosition < it.size)
                            it.get(dragStartPosition)
                        else
                            null
                    }
                    (binding?.tunnelList?.adapter as? ObservableKeyedRecyclerViewAdapter<*, *>)
                        ?.suppressListCallbacks = true
                    viewHolder.itemView.apply {
                        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        animate().scaleX(1.02f).scaleY(1.02f).alpha(0.95f).setDuration(120).start()
                        elevation = 8f
                    }
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.apply {
                    animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start()
                    elevation = 0f
                }
                val adapter = recyclerView.adapter as? ObservableKeyedRecyclerViewAdapter<*, *>
                adapter?.suppressListCallbacks = false
                adapter?.notifyDataSetChanged()
                // Hold without moving: enter multi-select for deletion.
                val tunnel = dragTunnel
                if (!dragMoved && actionMode == null && tunnel != null &&
                    binding?.tunnels?.contains(tunnel) == true
                ) {
                    actionModeListener.toggleItemChecked(tunnel)
                }
                dragStartPosition = RecyclerView.NO_POSITION
                dragMoved = false
                dragTunnel = null
            }
        }
        ItemTouchHelper(callback).attachToRecyclerView(recycler)
    }

    private fun showSnackbar(message: CharSequence) {
        val binding = binding
        if (binding != null)
            Snackbar.make(binding.mainContainer, message, Snackbar.LENGTH_LONG)
                .setAnchorView(binding.createFab)
                .show()
        else
            Toast.makeText(activity ?: Application.get(), message, Toast.LENGTH_SHORT).show()
    }

    private fun viewForTunnel(tunnel: ObservableTunnel, tunnels: List<*>): MultiselectableRelativeLayout? {
        return binding?.tunnelList?.findViewHolderForAdapterPosition(tunnels.indexOf(tunnel))?.itemView as? MultiselectableRelativeLayout
    }

    private inner class ActionModeListener : ActionMode.Callback {
        // Selection holds the tunnels themselves, not row positions, so
        // list changes (insert/remove/reorder) cannot retarget it.
        val checkedItems: MutableCollection<ObservableTunnel> = HashSet()
        private var resources: Resources? = null

        fun getCheckedItemNames(): ArrayList<String> {
            return ArrayList(checkedItems.map { it.name })
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            return when (item.itemId) {
                R.id.menu_action_delete -> {
                    val activity = activity ?: return true
                    val copyCheckedItems = HashSet(checkedItems)
                    binding?.createFab?.apply {
                        visibility = View.VISIBLE
                        scaleX = 1f
                        scaleY = 1f
                    }
                    activity.lifecycleScope.launch {
                        try {
                            val tunnels = Application.getTunnelManager().getTunnels()
                            val tunnelsToDelete = copyCheckedItems.filter { tunnels.contains(it) }
                            val results = tunnelsToDelete.map {
                                async(SupervisorJob()) {
                                    try {
                                        Result.success(it.deleteAsync())
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        Result.failure(e)
                                    }
                                }
                            }.awaitAll()
                            val deletedCount = results.count { it.isSuccess }
                            val firstError = results.firstNotNullOfOrNull { it.exceptionOrNull() }
                            onTunnelDeletionFinished(
                                deletedCount,
                                results.size - deletedCount,
                                firstError
                            )
                        } catch (e: Throwable) {
                            onTunnelDeletionFinished(0, copyCheckedItems.size, e)
                        }
                    }
                    checkedItems.clear()
                    mode.finish()
                    true
                }

                R.id.menu_action_select_all -> {
                    lifecycleScope.launch {
                        val tunnels = Application.getTunnelManager().getTunnels()
                        for (tunnel in tunnels) {
                            setItemChecked(tunnel, true)
                        }
                    }
                    true
                }

                else -> false
            }
        }

        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            actionMode = mode
            backPressedCallback?.isEnabled = true
            if (activity != null) {
                resources = activity!!.resources
            }
            animateFab(binding?.createFab, false)
            mode.menuInflater.inflate(R.menu.tunnel_list_action_mode, menu)
            binding?.tunnelList?.adapter?.notifyDataSetChanged()
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            backPressedCallback?.isEnabled = false
            resources = null
            animateFab(binding?.createFab, true)
            checkedItems.clear()
            binding?.tunnelList?.adapter?.notifyDataSetChanged()
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            updateTitle(mode)
            return false
        }

        fun setItemChecked(tunnel: ObservableTunnel, checked: Boolean) {
            if (checked) {
                checkedItems.add(tunnel)
            } else {
                checkedItems.remove(tunnel)
            }
            val adapter = if (binding == null) null else binding!!.tunnelList.adapter
            if (actionMode == null && !checkedItems.isEmpty() && activity != null) {
                (activity as AppCompatActivity).startSupportActionMode(this)
            } else if (actionMode != null && checkedItems.isEmpty()) {
                actionMode!!.finish()
            }
            // Resolve the row only for the refresh; identity is the tunnel.
            val position = binding?.tunnels?.indexOf(tunnel) ?: -1
            if (position >= 0)
                adapter?.notifyItemChanged(position)
            updateTitle(actionMode)
        }

        fun toggleItemChecked(tunnel: ObservableTunnel) {
            setItemChecked(tunnel, !checkedItems.contains(tunnel))
        }

        private fun updateTitle(mode: ActionMode?) {
            if (mode == null) {
                return
            }
            val count = checkedItems.size
            if (count == 0) {
                mode.title = ""
            } else {
                val res = resources ?: activity?.resources ?: return
                mode.title = res.getQuantityString(R.plurals.delete_title, count, count)
            }
        }

        private fun animateFab(view: View?, show: Boolean) {
            view ?: return
            val animation = AnimationUtils.loadAnimation(
                context, if (show) R.anim.scale_up else R.anim.scale_down
            )
            animation.setAnimationListener(object : Animation.AnimationListener {
                override fun onAnimationRepeat(animation: Animation?) {
                }

                override fun onAnimationEnd(animation: Animation?) {
                    if (!show) view.visibility = View.GONE
                }

                override fun onAnimationStart(animation: Animation?) {
                    if (show) view.visibility = View.VISIBLE
                }
            })
            view.startAnimation(animation)
        }
    }

    companion object {
        private const val CHECKED_ITEMS = "CHECKED_ITEMS"
        private const val TAG = "AmneziaWG/TunnelListFragment"
    }
}
