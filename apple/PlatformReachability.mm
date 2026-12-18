//////////////////////////////////////////////////////////////////////////////
//
// This file is part of the Corona game engine.
// For overview and more information on licensing please refer to README.md 
// Home page: https://github.com/coronalabs/corona
// Contact: support@coronalabs.com
//
//////////////////////////////////////////////////////////////////////////////


#include "PlatformReachability.h"

#include "AppleNetworkSupport.h"

#include <TargetConditionals.h>
#include <dlfcn.h>
#include <objc/message.h>


// ----------------------------------------------------------------------------
// Connection type (Network.framework's path monitor) and Mac Wi-Fi signal (CoreWLAN).
// Both frameworks are opened at run time, so apps, templates and plugins need no new link flags.
// ----------------------------------------------------------------------------

NSString * const CoronaConnectionTypeDidChangeNotification = @"CoronaConnectionTypeDidChangeNotification";

namespace
{

// Network.framework C API, called through pointers (its objects are ObjC objects)
typedef id (*PathMonitorCreateFn)( void );
typedef void (*PathMonitorSetQueueFn)( id, dispatch_queue_t );
typedef void (*PathMonitorSetUpdateHandlerFn)( id, void (^)( id ) );
typedef void (*PathMonitorStartFn)( id );
typedef int (*PathGetStatusFn)( id );
typedef bool (*PathUsesInterfaceTypeFn)( id, int );

// Values of nw_path_status_t and nw_interface_type_t
enum { kPathStatusSatisfied = 1 };
enum { kInterfaceOther = 0, kInterfaceWiFi = 1, kInterfaceCellular = 2, kInterfaceWired = 3 };

// Guarded by the lock below; written on the monitor's queue, read on the main thread
const char *sConnectionType = NULL;
bool sHasPath = false;
NSObject *sLock = nil;
dispatch_semaphore_t sFirstPath = NULL;

const char*
ConnectionTypeForPath( id path, PathGetStatusFn getStatus, PathUsesInterfaceTypeFn usesType )
{
	if ( kPathStatusSatisfied != getStatus( path ) )
	{
		return "none";
	}
	if ( usesType( path, kInterfaceWired ) )
	{
		return "ethernet";
	}
	if ( usesType( path, kInterfaceWiFi ) )
	{
		return "wifi";
	}
	if ( usesType( path, kInterfaceCellular ) )
	{
		return "mobile";
	}
	return NULL; // Connected some other way (e.g. a link this API can't name): unknown
}

// Starts the shared path monitor once. Returns false when Network.framework isn't there.
bool
StartPathMonitor()
{
	static bool sStarted = false;
	static dispatch_once_t sOnce;
	dispatch_once( &sOnce, ^{
		void *lib = dlopen( "/System/Library/Frameworks/Network.framework/Network", RTLD_LAZY );
		if ( ! lib )
		{
			return;
		}
		PathMonitorCreateFn create = (PathMonitorCreateFn)dlsym( lib, "nw_path_monitor_create" );
		PathMonitorSetQueueFn setQueue = (PathMonitorSetQueueFn)dlsym( lib, "nw_path_monitor_set_queue" );
		PathMonitorSetUpdateHandlerFn setHandler = (PathMonitorSetUpdateHandlerFn)dlsym( lib, "nw_path_monitor_set_update_handler" );
		PathMonitorStartFn start = (PathMonitorStartFn)dlsym( lib, "nw_path_monitor_start" );
		PathGetStatusFn getStatus = (PathGetStatusFn)dlsym( lib, "nw_path_get_status" );
		PathUsesInterfaceTypeFn usesType = (PathUsesInterfaceTypeFn)dlsym( lib, "nw_path_uses_interface_type" );
		if ( ! ( create && setQueue && setHandler && start && getStatus && usesType ) )
		{
			return;
		}

		sLock = [[NSObject alloc] init];
		sFirstPath = dispatch_semaphore_create( 0 );

		id monitor = create(); // Kept for the life of the app
		setQueue( monitor, dispatch_queue_create( "com.coronalabs.network.path", DISPATCH_QUEUE_SERIAL ) );
		setHandler( monitor, ^( id path ) {
			const char *type = ConnectionTypeForPath( path, getStatus, usesType );
			bool changed = false;
			bool first = false;
			@synchronized( sLock )
			{
				first = ! sHasPath;
				changed = ! first && ( type != sConnectionType );
				sConnectionType = type;
				sHasPath = true;
			}
			if ( first )
			{
				dispatch_semaphore_signal( sFirstPath );
			}
			if ( changed )
			{
				// Lua listeners run on the main thread
				dispatch_async( dispatch_get_main_queue(), ^{
					[[NSNotificationCenter defaultCenter] postNotificationName:CoronaConnectionTypeDidChangeNotification object:nil];
				} );
			}
		} );
		start( monitor );
		sStarted = true;
	} );
	return sStarted;
}

#if TARGET_OS_OSX
// Wi-Fi signal of the Mac's Wi-Fi interface in dBm. Reading it needs no location permission
// (the network name would, and isn't read). Returns false when not known.
bool
GetWiFiSignal( int& outSignal )
{
	static Class sClientClass = Nil;
	static dispatch_once_t sOnce;
	dispatch_once( &sOnce, ^{
		if ( dlopen( "/System/Library/Frameworks/CoreWLAN.framework/CoreWLAN", RTLD_LAZY ) )
		{
			sClientClass = NSClassFromString( @"CWWiFiClient" );
		}
	} );
	if ( ! sClientClass )
	{
		return false;
	}

	id client = ((id (*)( id, SEL ))objc_msgSend)( sClientClass, sel_registerName( "sharedWiFiClient" ) );
	id wifi = client ? ((id (*)( id, SEL ))objc_msgSend)( client, sel_registerName( "interface" ) ) : nil;
	if ( ! wifi )
	{
		return false;
	}
	NSInteger rssi = ((NSInteger (*)( id, SEL ))objc_msgSend)( wifi, sel_registerName( "rssiValue" ) );
	if ( rssi >= 0 || rssi < -126 ) // 0 when not associated
	{
		return false;
	}
	outSignal = (int)rssi;
	return true;
}

// Bars 0-4, the same mapping as Android's (-100 dBm or weaker is 0, -55 dBm or stronger is 4)
int
WiFiBarsForSignal( int rssi )
{
	const int kMinSignal = -100;
	const int kMaxSignal = -55;
	if ( rssi <= kMinSignal )
	{
		return 0;
	}
	if ( rssi >= kMaxSignal )
	{
		return 4;
	}
	return (int)( (float)( rssi - kMinSignal ) * 4.0f / (float)( kMaxSignal - kMinSignal ) );
}
#endif // TARGET_OS_OSX

} // namespace

const char*
CoronaGetConnectionType()
{
	if ( ! StartPathMonitor() )
	{
		return NULL;
	}

	@synchronized( sLock )
	{
		if ( sHasPath )
		{
			return sConnectionType;
		}
	}

	// Asked straight after start-up: the first path normally arrives within a few milliseconds
	if ( 0 == dispatch_semaphore_wait( sFirstPath, dispatch_time( DISPATCH_TIME_NOW, 500 * NSEC_PER_MSEC ) ) )
	{
		dispatch_semaphore_signal( sFirstPath ); // Let any other waiter through too
	}

	@synchronized( sLock )
	{
		return sHasPath ? sConnectionType : NULL;
	}
}

void
CoronaSetConnectionFields( lua_State *L, int tableIndex )
{
	const char *type = CoronaGetConnectionType();
	if ( type )
	{
		lua_pushstring( L, type );
		lua_setfield( L, tableIndex, "connectionType" );
	}

#if TARGET_OS_OSX
	int signal = 0;
	if ( type && 0 == strcmp( type, "wifi" ) && GetWiFiSignal( signal ) )
	{
		lua_pushinteger( L, signal );
		lua_setfield( L, tableIndex, "wifiSignal" );
		lua_pushinteger( L, WiFiBarsForSignal( signal ) );
		lua_setfield( L, tableIndex, "wifiStrength" );
	}
#endif
}

// ----------------------------------------------------------------------------
	
const char PlatformReachability::kReachabilityListenerEvent[] = "networkStatus";

// ----------------------------------------------------------------------------

PlatformReachability::PlatformReachability( lua_State* L, PlatformReachabilityType type, const char* address)
    : fListenerRef( nil ), fLuaState(L), fLastDispatched( nil )
{
	debug(@"Creating platform reachability for: %s", address);
    fAddress = [[NSString alloc] initWithUTF8String:address];

	// Start watching the connection type now, so the first event already knows it
	CoronaGetConnectionType();
}

PlatformReachability::~PlatformReachability()
{
	fListenerRef = nil;
	debug(@"releasing platform reachability for: %@", fAddress);
	[fAddress release];
	[fLastDispatched release];
}

bool
PlatformReachability::IsValid() const
{
	return false;
}

bool
PlatformReachability::IsReachable() const
{
	return false;
}

bool
PlatformReachability::IsConnectionRequired() const
{
	return false;
}

bool
PlatformReachability::IsConnectionOnDemand() const
{
	return false;
}

bool
PlatformReachability::IsInteractionRequired() const
{
	return false;
}

bool
PlatformReachability::IsReachableViaCellular() const
{
	return false;
}

bool
PlatformReachability::IsReachableViaWiFi() const
{
	return false;
}

void PlatformReachability::SetListener( lua_State *L, CoronaLuaRef ref )
{
	if ( nil != fListenerRef )
	{
		CoronaLuaDeleteRef( L, fListenerRef );
	}
	fListenerRef = ref;
}

void PlatformReachability::InvokeCallback() const
{
	if ( nil == fListenerRef )
	{
		debug(@"Not dispatching networkStatus event for address: %@, listener was detached", fAddress);
	}
	else
	{
		// Only the connection itself (reachable or not, and how) makes an event; Wi-Fi signal changes don't
		const char *type = CoronaGetConnectionType();
		NSString *state = [NSString stringWithFormat:@"%d%d%d%d%d%d %s",
			IsReachable(), IsConnectionRequired(), IsConnectionOnDemand(), IsInteractionRequired(),
			IsReachableViaCellular(), IsReachableViaWiFi(), type ? type : "?"];
		if ( fLastDispatched && [fLastDispatched isEqualToString:state] )
		{
			debug(@"Not dispatching networkStatus event for address: %@, nothing changed", fAddress);
			return;
		}
		[fLastDispatched release];
		fLastDispatched = [state retain];

		debug(@"Dispatching networkStatus event for address: %@", fAddress);

		CoronaLuaNewEvent( fLuaState, kReachabilityListenerEvent );

		lua_pushstring( fLuaState, [fAddress UTF8String] );
		lua_setfield( fLuaState, -2, "address" );

		lua_pushboolean( fLuaState, IsReachable() );
		lua_setfield( fLuaState, -2, "isReachable" );

		lua_pushboolean( fLuaState, IsConnectionRequired() );
		lua_setfield( fLuaState, -2, "isConnectionRequired" );

		lua_pushboolean( fLuaState, IsConnectionOnDemand() );
		lua_setfield( fLuaState, -2, "isConnectionOnDemand" );

		lua_pushboolean( fLuaState, IsInteractionRequired() );
		lua_setfield( fLuaState, -2, "isInteractionRequired" );

		lua_pushboolean( fLuaState, IsReachableViaCellular() );
		lua_setfield( fLuaState, -2, "isReachableViaCellular" );

		lua_pushboolean( fLuaState, IsReachableViaWiFi() );
		lua_setfield( fLuaState, -2, "isReachableViaWiFi" );

		CoronaSetConnectionFields( fLuaState, lua_gettop( fLuaState ) );

		CoronaLuaDispatchEvent( fLuaState, fListenerRef, 0 );
	}
}

// ----------------------------------------------------------------------------
