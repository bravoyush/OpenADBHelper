package com.github.adbhelper.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.adbhelper.R
import com.github.adbhelper.databinding.ItemRecentDeviceBinding

data class DeviceEntry(
    val name: String,
    val address: String,
    val isDiscovered: Boolean = false
)

class RecentDevicesAdapter(
    private var devices: MutableList<DeviceEntry>,
    private val onConnectClick: (DeviceEntry) -> Unit,
    private val onRemoveClick: (DeviceEntry) -> Unit
) : RecyclerView.Adapter<RecentDevicesAdapter.ViewHolder>() {

    class ViewHolder(val binding: ItemRecentDeviceBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemRecentDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val device = devices[position]
        holder.binding.tvDeviceName.text = device.name
        holder.binding.tvDeviceAddress.text = device.address

        if (device.isDiscovered) {
            holder.binding.ivDeviceIcon.setImageResource(R.drawable.ic_phone_android)
            holder.binding.btnItemRemove.visibility = View.GONE
        } else {
            holder.binding.ivDeviceIcon.setImageResource(R.drawable.ic_phone_android)
            holder.binding.btnItemRemove.visibility = View.VISIBLE
        }

        holder.binding.cardDevice.setOnClickListener {
            onConnectClick(device)
        }

        holder.binding.btnItemRemove.setOnClickListener {
            onRemoveClick(device)
        }

        holder.binding.cardDevice.setOnLongClickListener {
            onRemoveClick(device)
            true
        }
    }

    override fun getItemCount(): Int = devices.size

    fun updateData(newDevices: List<DeviceEntry>) {
        devices.clear()
        devices.addAll(newDevices)
        notifyDataSetChanged()
    }
}
