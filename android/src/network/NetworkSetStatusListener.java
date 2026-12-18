//////////////////////////////////////////////////////////////////////////////
//
// This file is part of the Corona game engine.
// For overview and more information on licensing please refer to README.md
// Home page: https://github.com/coronalabs/corona
// Contact: support@coronalabs.com
//
//////////////////////////////////////////////////////////////////////////////
package network;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.ansca.corona.CoronaEnvironment;
import com.ansca.corona.CoronaLua;
import com.ansca.corona.CoronaRuntime;
import com.ansca.corona.CoronaRuntimeTask;
import com.ansca.corona.CoronaRuntimeTaskDispatcher;
import com.naef.jnlua.LuaState;

import java.util.HashMap;
import java.util.Map;

/**
 * Implements network.setStatusListener( hostName, listener ) in Lua.
 * <p>
 * Android reports the device's connection, not whether one host can be reached, so every host's listener
 * hears the same thing. An event is sent once after a listener is set and then whenever the connection
 * changes: connected or offline, or Ethernet, Wi-Fi or mobile data. Wi-Fi signal changes send nothing.
 * The event has Apple's fields (isReachableViaWiFi means reachable without mobile data, as on Apple,
 * so it is true on Ethernet too) plus connectionType, wifiSignal and wifiStrength.
 */
public class NetworkSetStatusListener implements com.naef.jnlua.NamedJavaFunction
{
	private static final String EVENT_NAME = "networkStatus";

	/** Connection changes come in bursts; wait this long for them to settle before reporting. */
	private static final long SETTLE_MILLISECONDS = 250;

	private static final class Listener
	{
		int luaRef;
		String lastKey; // null until the first event
	}

	private final LuaLoader fLoader;
	private final Map<String, Listener> fListeners = new HashMap<String, Listener>();
	private final Handler fHandler = new Handler(Looper.getMainLooper());
	private Object fNetworkCallback; // ConnectivityManager.NetworkCallback on Android 7+
	private BroadcastReceiver fReceiver; // Older Android

	private final Runnable fCheck = new Runnable()
	{
		@Override
		public void run()
		{
			check();
		}
	};

	public NetworkSetStatusListener(LuaLoader loader)
	{
		fLoader = loader;
	}

	@Override
	public String getName()
	{
		return "setStatusListener";
	}

	/**
	 * Warning! This method is not called on the main UI thread.
	 */
	@Override
	public int invoke(LuaState L)
	{
		if (L.type(1) != com.naef.jnlua.LuaType.STRING)
		{
			// Logged, not raised, as on Apple
			NetworkRequest.paramValidationFailure(L, "First argument to network.setStatusListener() should be a host name string");
			return 0;
		}
		String host = L.toString(1);

		if (L.isNoneOrNil(2))
		{
			synchronized (fListeners)
			{
				Listener old = fListeners.remove(host);
				if (old != null)
				{
					CoronaLua.deleteRef(L, old.luaRef);
				}
				if (fListeners.isEmpty())
				{
					stopWatching();
				}
			}
			return 0;
		}

		if (!CoronaLua.isListener(L, 2, EVENT_NAME))
		{
			NetworkRequest.paramValidationFailure(L, "Second argument to network.setStatusListener(), if provided, must be a listener or nil");
			return 0;
		}

		Context context = CoronaEnvironment.getApplicationContext();
		context.enforceCallingOrSelfPermission(android.Manifest.permission.ACCESS_NETWORK_STATE,
				"network.setStatusListener() needs android.permission.ACCESS_NETWORK_STATE");

		int ref = CoronaLua.newRef(L, 2);
		synchronized (fListeners)
		{
			Listener listener = fListeners.get(host);
			if (listener != null)
			{
				// Same host: swap the listener, keep what it was last told
				CoronaLua.deleteRef(L, listener.luaRef);
				listener.luaRef = ref;
				return 0;
			}
			listener = new Listener();
			listener.luaRef = ref;
			fListeners.put(host, listener);
			startWatching();
		}

		// The first event, once this call has returned
		scheduleCheck();
		return 0;
	}

	/** Forgets every listener and stops watching (the Lua state is going away). */
	void reset()
	{
		synchronized (fListeners)
		{
			fListeners.clear();
			stopWatching();
		}
	}

	private void scheduleCheck()
	{
		fHandler.removeCallbacks(fCheck);
		fHandler.postDelayed(fCheck, SETTLE_MILLISECONDS);
	}

	private void startWatching()
	{
		if ((fNetworkCallback != null) || (fReceiver != null))
		{
			return;
		}
		Context context = CoronaEnvironment.getApplicationContext();
		final ConnectivityManager cm = (ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
		if ((Build.VERSION.SDK_INT >= 24) && (cm != null))
		{
			// Signal strength changes come in as capability changes too; check() ignores them
			ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback()
			{
				@Override
				public void onAvailable(Network network) { scheduleCheck(); }
				@Override
				public void onLost(Network network) { scheduleCheck(); }
				@Override
				public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) { scheduleCheck(); }
				@Override
				public void onLinkPropertiesChanged(Network network, LinkProperties properties) { scheduleCheck(); }
			};
			try
			{
				cm.registerDefaultNetworkCallback(callback);
				fNetworkCallback = callback;
				return;
			}
			catch (Exception ex)
			{
				// Fall back to the broadcast
			}
		}

		fReceiver = new BroadcastReceiver()
		{
			@Override
			public void onReceive(Context context, Intent intent)
			{
				scheduleCheck();
			}
		};
		try
		{
			context.registerReceiver(fReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
		}
		catch (Exception ex)
		{
			fReceiver = null;
		}
	}

	private void stopWatching()
	{
		fHandler.removeCallbacks(fCheck);
		Context context = CoronaEnvironment.getApplicationContext();
		if (fNetworkCallback != null)
		{
			try
			{
				ConnectivityManager cm = (ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
				cm.unregisterNetworkCallback((ConnectivityManager.NetworkCallback)fNetworkCallback);
			}
			catch (Exception ex)
			{
				// Already gone
			}
			fNetworkCallback = null;
		}
		if (fReceiver != null)
		{
			try
			{
				context.unregisterReceiver(fReceiver);
			}
			catch (Exception ex)
			{
				// Already gone
			}
			fReceiver = null;
		}
	}

	/** On the main thread: reads the connection and sends an event to each listener that hasn't heard it. */
	private void check()
	{
		final NetworkStatus status;
		try
		{
			status = NetworkStatus.read(CoronaEnvironment.getApplicationContext());
		}
		catch (Exception ex)
		{
			return;
		}
		String key = status.connectionKey();

		final Map<String, Integer> toTell = new HashMap<String, Integer>();
		synchronized (fListeners)
		{
			for (Map.Entry<String, Listener> entry : fListeners.entrySet())
			{
				if (!key.equals(entry.getValue().lastKey))
				{
					entry.getValue().lastKey = key;
					toTell.put(entry.getKey(), entry.getValue().luaRef);
				}
			}
		}
		if (toTell.isEmpty())
		{
			return;
		}

		CoronaRuntimeTaskDispatcher dispatcher = fLoader.getRuntimeTaskDispatcher();
		if (dispatcher == null)
		{
			return;
		}
		dispatcher.send(new CoronaRuntimeTask()
		{
			@Override
			public void executeUsing(CoronaRuntime runtime)
			{
				LuaState L = runtime.getLuaState();
				for (Map.Entry<String, Integer> entry : toTell.entrySet())
				{
					// Skip a listener removed or replaced since
					synchronized (fListeners)
					{
						Listener listener = fListeners.get(entry.getKey());
						if ((listener == null) || (listener.luaRef != entry.getValue()))
						{
							continue;
						}
					}
					dispatch(L, entry.getKey(), entry.getValue(), status);
				}
			}
		});
	}

	private static void dispatch(LuaState L, String host, int luaRef, NetworkStatus status)
	{
		try
		{
			CoronaLua.newEvent(L, EVENT_NAME);
			int eventIndex = L.getTop();
			L.pushString(host);
			L.setField(eventIndex, "address");
			L.pushBoolean(status.isConnected);
			L.setField(eventIndex, "isReachable");
			L.pushBoolean(false);
			L.setField(eventIndex, "isConnectionRequired");
			L.pushBoolean(false);
			L.setField(eventIndex, "isConnectionOnDemand");
			L.pushBoolean(false);
			L.setField(eventIndex, "isInteractionRequired");
			L.pushBoolean(status.isConnected && status.isMobile());
			L.setField(eventIndex, "isReachableViaCellular");
			L.pushBoolean(status.isConnected && !status.isMobile());
			L.setField(eventIndex, "isReachableViaWiFi");
			status.setFields(L, eventIndex);
			CoronaLua.dispatchEvent(L, luaRef, 0);
		}
		catch (Exception ex)
		{
			ex.printStackTrace();
		}
	}
}
