//////////////////////////////////////////////////////////////////////////////
//
// This file is part of the Corona game engine.
// For overview and more information on licensing please refer to README.md 
// Home page: https://github.com/coronalabs/corona
// Contact: support@coronalabs.com
//
//////////////////////////////////////////////////////////////////////////////
package network;

/**
 * Implements the network getConnectionStatus() function in Lua.
 */
public class NetworkGetConnectionStatus implements com.naef.jnlua.NamedJavaFunction 
{
	private LuaLoader fLoader;

	public NetworkGetConnectionStatus(LuaLoader loader)
	{
		this.fLoader = loader;
	}

	/**
	 * Gets the name of the Lua function as it would appear in the Lua script.
	 * @return Returns the name of the custom Lua function.
	 */
	@Override
	public String getName() 
	{
		return "getConnectionStatus";
	}
	
	/**
	 * This method is called when the Lua function is called.
	 * <p>
	 * Warning! This method is not called on the main UI thread.
	 * @param luaState Reference to the Lua state.
	 *                 Needed to retrieve the Lua function's parameters and to return values back to Lua.
	 * @return Returns the number of values to be returned by the Lua function.
	 */
	@Override
	public int invoke(com.naef.jnlua.LuaState luaState) 
	{
		// Fetch the device's network status.
		// Throws an exception if this application does not have the ACCESS_NETWORK_STATE permission.
		NetworkStatus status = NetworkStatus.read(com.ansca.corona.CoronaEnvironment.getApplicationContext());
		NetworkRequest.debug("Is connected: %b, type: %s, Wi-Fi signal: %s", status.isConnected, status.connectionType, status.wifiSignal);

		// Push the network status results back to Lua.
		// isMobile is true only on mobile data (it used to be true for anything but Wi-Fi, Ethernet too).
		luaState.newTable(0, 5);
		int luaTableStackIndex = luaState.getTop();
		luaState.pushBoolean(status.isConnected);
		luaState.setField(luaTableStackIndex, "isConnected");
		luaState.pushBoolean(status.isMobile());
		luaState.setField(luaTableStackIndex, "isMobile");
		status.setFields(luaState, luaTableStackIndex);
		return 1;
	}
}