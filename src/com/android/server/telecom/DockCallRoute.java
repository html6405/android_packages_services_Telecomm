/*
 * Copyright (C) 2013 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.telecom;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioDeviceAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.telecom.CallAudioState;
import android.telecom.Log;
import android.telecom.TelecomManager;

import java.util.List;

/** Explicit legacy analog dock output for the system Dialer. Guarded by the Telecom lock. */
final class DockCallRoute extends CallsManagerListenerBase {
    private static final AudioAttributes VOICE_COMMUNICATION = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build();
    private final CallsManager mCallsManager;
    private final AudioManager mAudioManager;
    private final AudioManager mDockCommunicationManager;
    private boolean mDeskDocked;
    private Call mSelectedCall;

    DockCallRoute(Context context, CallsManager callsManager, AudioManager audioManager) {
        mCallsManager = callsManager;
        mAudioManager = audioManager;
        // Use a separate route token so clearing Dock cannot clear the speaker request.
        mDockCommunicationManager = new AudioManager(context);
        mAudioManager.registerAudioDeviceCallback(new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                handleDevicesChanged(added);
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                handleDevicesChanged(removed);
            }
        }, new Handler(context.getMainLooper()));
        context.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context ignored, Intent intent) {
                synchronized (mCallsManager.getLock()) {
                    if (mSelectedCall != null && eligibleCall() != mSelectedCall) {
                        clear();
                    }
                    notifyDialer();
                }
            }
        }, new IntentFilter(TelecomManager.ACTION_CURRENT_TTY_MODE_CHANGED),
                Context.RECEIVER_NOT_EXPORTED);
        BroadcastReceiver dockReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ignored, Intent intent) {
                synchronized (mCallsManager.getLock()) {
                    final boolean wasDeskDocked = mDeskDocked;
                    mDeskDocked = isDeskDocked(intent);
                    if (!mDeskDocked) {
                        onDockUnavailable();
                    } else if (!wasDeskDocked) {
                        onDockAttached();
                    }
                    notifyDialer();
                }
            }
        };
        synchronized (mCallsManager.getLock()) {
            Intent dockState = context.registerReceiver(dockReceiver,
                    new IntentFilter(Intent.ACTION_DOCK_EVENT), Context.RECEIVER_NOT_EXPORTED);
            mDeskDocked = isDeskDocked(dockState);
        }
        mAudioManager.addOnDevicesForAttributesChangedListener(VOICE_COMMUNICATION,
                context.getMainExecutor(), (attributes, devices) -> {
                    synchronized (mCallsManager.getLock()) {
                        if (isDeskDockedRouteRelevant()) {
                            notifyDialer();
                        }
                    }
                });
    }

    private void handleDevicesChanged(AudioDeviceInfo[] devices) {
        for (AudioDeviceInfo device : devices) {
            if (device.isSink() && device.getType() == AudioDeviceInfo.TYPE_DOCK_ANALOG) {
                synchronized (mCallsManager.getLock()) {
                    if (availableDock() == null) {
                        onDockUnavailable();
                    }
                    notifyDialer();
                }
                return;
            }
        }
    }

    private static boolean isDeskDocked(Intent intent) {
        int state = intent == null ? Intent.EXTRA_DOCK_STATE_UNDOCKED
                : intent.getIntExtra(Intent.EXTRA_DOCK_STATE, Intent.EXTRA_DOCK_STATE_UNDOCKED);
        return state == Intent.EXTRA_DOCK_STATE_DESK
                || state == Intent.EXTRA_DOCK_STATE_LE_DESK
                || state == Intent.EXTRA_DOCK_STATE_HE_DESK;
    }

    private AudioDeviceInfo availableDock() {
        if (!mDeskDocked) {
            return null;
        }
        for (AudioDeviceInfo device : mAudioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (device.isSink() && device.getType() == AudioDeviceInfo.TYPE_DOCK_ANALOG) {
                return device;
            }
        }
        return null;
    }

    private Call eligibleCall() {
        Call call = mCallsManager.getForegroundCall();
        return call != null && call.getState() == CallState.ACTIVE
                && !mCallsManager.isInEmergencyCall() && !call.isEmergencyCall()
                && !call.isExternalCall() && !call.isSelfManaged()
                && mCallsManager.getCurrentTtyMode() == TelecomManager.TTY_MODE_OFF ? call : null;
    }

    CallAudioState forDialer(CallAudioState state) {
        AudioDeviceInfo dock = availableDock();
        if (state == null || state.getRoute() == CallAudioState.ROUTE_STREAMING
                || eligibleCall() == null || dock == null) {
            return state;
        }
        if (!canSelectFrom(state)) {
            return state;
        }
        final boolean selected = isVoiceRoutedToDock(dock);
        final int route = selected ? CallAudioState.ROUTE_ANALOG_DOCK : state.getRoute();
        return new CallAudioState(state.isMuted(), route,
                state.getSupportedRouteMask() | CallAudioState.ROUTE_ANALOG_DOCK,
                state.getActiveBluetoothDevice(), state.getSupportedBluetoothDevices());
    }

    void select() {
        Call call = eligibleCall();
        AudioDeviceInfo dock = availableDock();
        if (call == null || dock == null || mAudioManager.getMode() != AudioManager.MODE_IN_CALL) {
            return;
        }
        CallAudioState route = mCallsManager.getAudioState();
        // Let the normal route controller exit SCO or wired first.
        if (!canSelectFrom(route)) {
            return;
        }
        if (isVoiceRoutedToDock(dock)) {
            notifyDialer();
            return;
        }
        if (mDockCommunicationManager.setCommunicationDevice(dock)) {
            mSelectedCall = call;
            notifyDialer();
        } else {
            Log.w(this, "Analog dock communication route rejected");
        }
    }

    void clear() {
        if (mSelectedCall == null) {
            return;
        }
        mDockCommunicationManager.clearCommunicationDevice();
        mSelectedCall = null;
        notifyDialer();
    }

    private void onDockAttached() {
        final CallAudioState state = mCallsManager.getAudioState();
        if (eligibleCall() != null && mSelectedCall == null && state != null
                && state.getRoute() == CallAudioState.ROUTE_EARPIECE
                && (state.getSupportedRouteMask() & CallAudioState.ROUTE_SPEAKER) != 0) {
            mCallsManager.setAudioRoute(CallAudioState.ROUTE_SPEAKER, null);
        }
    }

    private void onDockUnavailable() {
        if (mSelectedCall == null) {
            return;
        }
        final boolean useSpeaker = mSelectedCall == eligibleCall()
                && canSelectFrom(mCallsManager.getAudioState());
        clear();
        if (useSpeaker) {
            mCallsManager.setAudioRoute(CallAudioState.ROUTE_SPEAKER, null);
        }
    }

    private boolean canSelectFrom(CallAudioState state) {
        return state != null && (state.getRoute() == CallAudioState.ROUTE_SPEAKER
                || state.getRoute() == CallAudioState.ROUTE_EARPIECE);
    }

    private boolean isDeskDockedRouteRelevant() {
        return eligibleCall() != null && availableDock() != null;
    }

    private boolean isVoiceRoutedToDock(AudioDeviceInfo dock) {
        List<AudioDeviceAttributes> devices = mAudioManager.getDevicesForAttributes(
                VOICE_COMMUNICATION);
        return devices.size() == 1
                && devices.get(0).getType() == AudioDeviceInfo.TYPE_DOCK_ANALOG
                && dock.getAddress().equals(devices.get(0).getAddress());
    }

    private void notifyDialer() {
        mCallsManager.onManualDockRouteChanged();
    }

    @Override
    public void onCallStateChanged(Call call, int oldState, int newState) {
        if (mSelectedCall != null && (call == mSelectedCall && newState != CallState.ACTIVE
                || eligibleCall() != mSelectedCall)) {
            clear();
        }
        notifyDialer();
    }

    @Override
    public void onCallRemoved(Call call) {
        if (call == mSelectedCall) {
            clear();
        }
        notifyDialer();
    }
}
