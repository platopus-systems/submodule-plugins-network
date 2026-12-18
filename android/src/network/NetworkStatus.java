//////////////////////////////////////////////////////////////////////////////
//
// This file is part of the Corona game engine.
// For overview and more information on licensing please refer to README.md
// Home page: https://github.com/coronalabs/corona
// Contact: support@coronalabs.com
//
//////////////////////////////////////////////////////////////////////////////
package network;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import com.naef.jnlua.LuaState;

/**
 * The device's connection: connected or not, how (Ethernet, Wi-Fi or mobile data) and, on Wi-Fi, the signal.
 * Used by network.getConnectionStatus() and the networkStatus events.
 * <p>
 * The Wi-Fi signal needs android.permission.ACCESS_WIFI_STATE; without it the Wi-Fi values are nil.
 * The network name is never read, so no location permission is needed.
 */
final class NetworkStatus
{
	static final String TYPE_ETHERNET = "ethernet";
	static final String TYPE_WIFI = "wifi";
	static final String TYPE_MOBILE = "mobile";
	static final String TYPE_NONE = "none";

	/** WifiInfo.INVALID_RSSI */
	private static final int INVALID_RSSI = -127;

	boolean isConnected;

	/** "ethernet", "wifi", "mobile", "none", or null when connected some other way (e.g. Bluetooth). */
	String connectionType;

	/** Wi-Fi signal in dBm, e.g. -58; null when not on Wi-Fi or unknown. */
	Integer wifiSignal;

	/** Wi-Fi bars 0 to 4; null when wifiSignal is. */
	Integer wifiStrength;

	boolean isMobile()
	{
		return TYPE_MOBILE.equals(connectionType);
	}

	/** What a networkStatus event reports on (the Wi-Fi signal is left out: it changes all the time). */
	String connectionKey()
	{
		return isConnected + " " + connectionType;
	}

	/**
	 * Reads the connection now.
	 * @throws SecurityException when the app lacks android.permission.ACCESS_NETWORK_STATE.
	 */
	static NetworkStatus read(Context context)
	{
		NetworkStatus status = new NetworkStatus();
		status.connectionType = TYPE_NONE;

		context.enforceCallingOrSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE, null);
		ConnectivityManager cm = (ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
		if (cm == null)
		{
			return status;
		}

		NetworkInfo activeNetwork = cm.getActiveNetworkInfo();
		status.isConnected = (activeNetwork != null) && activeNetwork.isConnectedOrConnecting();
		if (!status.isConnected)
		{
			return status;
		}

		NetworkCapabilities capabilities = null;
		if (Build.VERSION.SDK_INT >= 23)
		{
			try
			{
				capabilities = cm.getNetworkCapabilities(cm.getActiveNetwork());
			}
			catch (Exception ex)
			{
				capabilities = null;
			}
		}
		status.connectionType = (capabilities != null) ? typeOf(capabilities) : typeOf(activeNetwork);

		if (TYPE_WIFI.equals(status.connectionType))
		{
			Integer rssi = readWifiSignal(context, capabilities);
			if (rssi != null)
			{
				status.wifiSignal = rssi;
				status.wifiStrength = barsFor(rssi);
			}
		}
		return status;
	}

	private static String typeOf(NetworkCapabilities capabilities)
	{
		// A VPN says which network it runs over on most devices, so check the real links first
		if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
		{
			return TYPE_ETHERNET;
		}
		if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
		{
			return TYPE_WIFI;
		}
		if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
		{
			return TYPE_MOBILE;
		}
		return null;
	}

	@SuppressWarnings("deprecation")
	private static String typeOf(NetworkInfo info)
	{
		switch (info.getType())
		{
			case ConnectivityManager.TYPE_ETHERNET:
				return TYPE_ETHERNET;
			case ConnectivityManager.TYPE_WIFI:
				return TYPE_WIFI;
			case ConnectivityManager.TYPE_MOBILE:
			case ConnectivityManager.TYPE_MOBILE_DUN:
			case ConnectivityManager.TYPE_MOBILE_HIPRI:
			case ConnectivityManager.TYPE_MOBILE_MMS:
			case ConnectivityManager.TYPE_MOBILE_SUPL:
			case ConnectivityManager.TYPE_WIMAX:
				return TYPE_MOBILE;
			default:
				return null;
		}
	}

	@SuppressWarnings("deprecation")
	private static Integer readWifiSignal(Context context, NetworkCapabilities capabilities)
	{
		if (context.checkCallingOrSelfPermission(Manifest.permission.ACCESS_WIFI_STATE) != PackageManager.PERMISSION_GRANTED)
		{
			return null;
		}

		try
		{
			WifiInfo info = null;
			if ((Build.VERSION.SDK_INT >= 31) && (capabilities != null)
					&& (capabilities.getTransportInfo() instanceof WifiInfo))
			{
				// Android 12+: the connection's own Wi-Fi details
				info = (WifiInfo)capabilities.getTransportInfo();
			}
			if (info == null)
			{
				WifiManager wifiManager = (WifiManager)context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
				info = (wifiManager != null) ? wifiManager.getConnectionInfo() : null;
			}
			if (info == null)
			{
				return null;
			}

			int rssi = info.getRssi();
			if ((rssi <= INVALID_RSSI) || (rssi >= 0))
			{
				return null;
			}
			return rssi;
		}
		catch (Exception ex)
		{
			return null;
		}
	}

	/** Bars 0 to 4, as Android has always counted them: -100 dBm or weaker is 0, -55 dBm or stronger is 4. */
	static int barsFor(int rssi)
	{
		final int minSignal = -100;
		final int maxSignal = -55;
		if (rssi <= minSignal)
		{
			return 0;
		}
		if (rssi >= maxSignal)
		{
			return 4;
		}
		return (int)((float)(rssi - minSignal) * 4.0f / (float)(maxSignal - minSignal));
	}

	/** Sets connectionType, wifiSignal and wifiStrength in the Lua table at the given index (nil fields are left out). */
	void setFields(LuaState L, int tableIndex)
	{
		if (connectionType != null)
		{
			L.pushString(connectionType);
			L.setField(tableIndex, "connectionType");
		}
		if (wifiSignal != null)
		{
			L.pushInteger(wifiSignal);
			L.setField(tableIndex, "wifiSignal");
			L.pushInteger(wifiStrength);
			L.setField(tableIndex, "wifiStrength");
		}
	}
}
