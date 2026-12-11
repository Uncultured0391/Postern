import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Scanner;
import java.util.concurrent.TimeUnit;



 // HOW THE PROGRAM IS ORGANIZED (god knows I need it)
 //====================================================================================
 //  1. SETUP           
 //  2. RUNNING COMMANDS
 //  3. VPN CONNECTION  
 //  4. DEVICE LIST      
 //  5. DISPLAY         
 //  6. ROUTING         
 //  7. MAIN          
 //====================================================================================
 
public class ClientManager {

    // ======================================================================
    // SECTION 1: SETUP
    // The program's variables and data types
    // Device object that holds one gateway's information.
    // ======================================================================

    // The VPS's address inside the VPN. Routed traffic is sent "via" this.
    static final String VPN_GATEWAY = "10.8.0.1";

    // Which device we are currently routed to (null means none at the moment).
    static Device connected = null;

    // The OpenVPN process
    static Process vpn = null;

    // an object for the Devices contains the Name, Ip range and its online status
    // Read values back with a dot: d.name, d.subnet, d.online
    static class Device {
        String name;      // e.g. "pi"
        String subnet;    // e.g. "10.100.1.0/24"
        boolean online;   // Check if its connected to the VPN

        // The constructor: runs when a Device is created and fills in the three values.
        Device(String name, String subnet, boolean online) {
            this.name = name;
            this.subnet = subnet;
            this.online = online;
        }
    }

    // ======================================================================
    // SECTION 2: RUNNING COMMANDS
    // Contains Methods for running commands through java
    // run()        when we want the command's text back (ping, ssh)
    // runVisible() when you may need to type into it (sudo password)
    // ======================================================================

    // Run a command and return everything it printed.
    // If the command fails, throw an error containing its message.
    // It gives up after 20 seconds instead of hanging forever.
    static String run(String... command) throws Exception {
        File out = File.createTempFile("cmd", ".txt");
        Process p = new ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(out)          // output goes to a temp file
            .start();
        if (!p.waitFor(20, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            out.delete();
            throw new Exception("Command timed out after 20 seconds: " + command[0]);
        }
        String output = new String(Files.readAllBytes(out.toPath()));
        out.delete();
        if (p.exitValue() != 0) {
            throw new Exception(output.trim());
        }
        return output;
    }

    // Run a command that may need the terminal (like a sudo password prompt).
    // Returns true if it succeeded.
    static boolean runVisible(String... command) throws Exception {
        Process p = new ProcessBuilder(command).inheritIO().start();
        return p.waitFor() == 0;
    }

    // ======================================================================
    // SECTION 3: THE VPN CONNECTION
    // Check the connection and establish it
    // Create a seperate log file to let the code read result messages
    // Add validation and messages for common errors
    // ======================================================================

    // Test if the VPN already up by pingin the tunnel
    static boolean vpnIsUp() {
        try {
            run("ping", "-c", "1", "-W", "2", VPN_GATEWAY);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // Start OpenVPN in the background and wait until the tunnel is ready.
    // Returns true once the log says the tunnel is up, false if it fails.
    static boolean startVpn(String configPath) throws Exception {
        if (!new File(configPath).exists()) {
            System.out.println("Config file not found?: " + configPath);
            return false;
        }

        // Ask for the sudo password now so it is remembered
        // when the next sudo command runs.
        if (!runVisible("sudo", "-v")) {
            System.out.println("Could not get sudo access.");
            return false;
        }

        // OpenVPN's output goes to a file so it doesn't mess up our menu.
        File logFile = new File("openvpn.log");
        vpn = new ProcessBuilder("sudo", "openvpn", "--config", configPath)
            .redirectErrorStream(true)
            .redirectOutput(logFile)
            .start();

        // Check the log once a second (up to 30 times) for the success line.
        System.out.println("[~] Connecting to the VPN...");
        for (int i = 0; i < 30; i++) {                  // wait up to about 30 seconds
            Thread.sleep(1000);
            if (!vpn.isAlive()) {
                System.out.println("[-] OpenVPN stopped early");
                vpn = null;
                return false;
            }
            String log = new String(Files.readAllBytes(logFile.toPath()));
            if (log.contains("Initialization Sequence Completed")) {
                System.out.println("[+] VPN connected.");
                return true;
            }
        }
        System.out.println("[-] Timed out waiting for the VPN");
        stopVpn();
        return false;
    }

    // Stop OpenVPN, but only if this program started it.
    // (If we didn't start it, vpn is null and we leave your VPN alone.)
    static void stopVpn() throws Exception {
        if (vpn == null) {
            return;
        }
        vpn.destroy();          // asks sudo to stop OpenVPN
        vpn.waitFor();
        vpn = null;
        System.out.println("[-] VPN disconnected.");
    }

    // ======================================================================
    // SECTION 4: READING THE DEVICE LIST
    // Turns text from the log in the VPS into a list of Device objects.
    // ======================================================================

    // Split the IP address of the devices 
    // Used by: getDevices, to write a subnet as "10.100.1.0/24".
    static int maskToPrefix(String mask) {
        int bits = 0;
        for (String part : mask.split("\\.")) {
            bits += Integer.bitCount(Integer.parseInt(part));
        }
        return bits;
    }

    // Ask the VPS for the device files and the live status, return a list.
    // One SSH call returns two things, split by a marker line:
    //   first half:  the ccd files, e.g.  pi:iroute 10.100.1.0 255.255.255.0
    //   second half: the status,    e.g.  CLIENT_LIST,pi,100.1.2.3:5555,10.8.0.2,...
    static ArrayList<Device> getDevices(String sshTarget) throws Exception {
        String remote = "cd /etc/openvpn/server/ccd && grep -H '' * ; echo ---STATUS---; "
            + "((sleep 0.5; echo 'status 2'; sleep 0.5; echo quit) | timeout 5 nc 127.0.0.1 7505"
            + " || echo STATUS_UNAVAILABLE)";
        String output = run("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5",
                            sshTarget, remote);

        // The output has two halves, split by our marker line.
        String[] parts = output.split("---STATUS---");
        String ccdText = parts[0];
        String statusText = "";
        if (parts.length > 1) {
            statusText = parts[1];
        }
        if (statusText.contains("STATUS_UNAVAILABLE")) {
            System.out.println("Warning: could not read online status.");
        }

        // Go through the first half one line at a time and build the list.
        ArrayList<Device> devices = new ArrayList<>();
        for (String line : ccdText.split("\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;                         
            }
            String name = line.substring(0, colon);
            String[] words = line.substring(colon + 1).trim().split(" ");

            // We only want lines like: iroute 10.100.1.0 255.255.255.0
            if (words.length == 3 && words[0].equals("iroute")) {
                String subnet = words[1] + "/" + maskToPrefix(words[2]);

                boolean online = statusText.contains("CLIENT_LIST," + name + ",");
                devices.add(new Device(name, subnet, online));
            }
        }
        return devices;
    }

    // ======================================================================
    // SECTION 5: DISPLAY
    // Pure output: prints the menu. It never runs commands or changes anything.
    // Reads: the device list and the "connected" variable.
    // Called by main, at the top of every menu loop.
    // ======================================================================

    // Print the numbered list.
    static void printDevices(ArrayList<Device> devices) {
        System.out.println();
        System.out.println("             === AVAILABLE GATEWAYS ===");
        System.out.println("============================================================");


        if (devices.size() == 0) {
            System.out.println("(No devices found)");
            System.out.println("============================================================");

        }
        for (int i = 0; i < devices.size(); i++) {
            Device d = devices.get(i);
            String status = d.online ? "ONLINE" : "OFFLINE";
            String marker = "";
            if (connected != null && connected.name.equals(d.name)) {
                marker = "   <-- Connected";
            }
            // %-12s = left-aligned text padded to 12 characters (keeps columns lined up)
            System.out.printf("%d) %-12s %-8s %-18s%s%n",
                i + 1, d.name, status, d.subnet, marker);
        }
        System.out.println();
        System.out.println("============================================================");
        System.out.println("[Number] Connect   [d] Disconnect   [r] Refresh   [q] Quit");
        System.out.println("============================================================");

    }

    // ==================================================================================
    // SECTION 6: ROUTING
    // Creates a virtual Ip range on your computer and assigns it to your selected device
    // ==================================================================================

    // Send traffic for this device's subnet into the VPN.
    // Just runds the command sudo ip route replace 10.100.1.0/24 via 10.8.0.1
    static void connect(Device d) throws Exception {
        if (!d.online) {
            System.out.println(d.name + " is offline.");
            return;
        }
        if (connected != null) {
            disconnect();                         // only one at a time
        }
        boolean ok = runVisible("sudo", "ip", "route", "replace",
                                d.subnet, "via", VPN_GATEWAY);
        if (ok) {
            connected = d;
            System.out.println("[+] Connected --> " + d.subnet + " is now reachable through " + d.name);
        } else {
            System.out.println("Could not add the route.");
        }
    }

    // Remove the route again.
    static void disconnect() throws Exception {
        if (connected == null) {
            System.out.println("Nothing connected.");
            return;
        }
        runVisible("sudo", "ip", "route", "del", connected.subnet, "via", VPN_GATEWAY);
        System.out.println("[-] Removed route to " + connected.name);
        connected = null;
    }

    // ======================================================================
    // SECTION 7: MAIN
    //   Step 1  make sure the VPN is up         (section 3)
    //   Step 2  load the devices, run the menu  (sections 4, 5, 6)
    //   Last    clean up and quit               (sections 6, 3)
    // ======================================================================

    public static void main(String[] args) throws Exception {
        // args[0] is the SSH target (e.g. root@10.8.0.1).
        // args[1], if given, is the path to your laptop's VPN config file.
        if (args.length < 1) {
            System.out.println("Usage: java ClientManager user@vps-address [path/to/.conf]");
            return;
        }
        String sshTarget = args[0];

        // Step 1: make sure the VPN is up.
        if (vpnIsUp()) {
            System.out.println("[~] VPN already connected.");
        } else if (args.length >= 2) {
            if (!startVpn(args[1])) {
                return;
            }
        } else {
            System.out.println("VPN is not connected and no config file was given.");
            return;
        }

        // Step 2: show the menu.
        // A failed first load is not fatal: you get a message and the menu (press r to retry).
        Scanner input = new Scanner(System.in);
        ArrayList<Device> devices = new ArrayList<>();
        try {
            devices = getDevices(sshTarget);
        } catch (Exception e) {
            System.out.println("Could not load devices: " + e.getMessage());
        }

        // The menu loop: print, read a line, act on it, repeat until q.
        while (true) {
            printDevices(devices);
            System.out.print("> ");
            String choice = input.nextLine().trim().toLowerCase();

            if (choice.equals("q")) {
                break;                                  // leave the loop
            } else if (choice.equals("r")) {
                try {
                    devices = getDevices(sshTarget);    // reload from the VPS
                } catch (Exception e) {
                    System.out.println("Could not refresh: " + e.getMessage());
                }
            } else if (choice.equals("d")) {
                disconnect();
            } else {
                // Anything else should be a device number.
                try {
                    int number = Integer.parseInt(choice);
                    if (number >= 1 && number <= devices.size()) {
                        // The menu counts from 1, the list counts from 0, so subtract 1.
                        connect(devices.get(number - 1));
                    } else {
                        System.out.println("No device with that number.");
                    }
                } catch (NumberFormatException e) {
                    System.out.println("Not a valid choice.");
                }
            }
        }

        // Tidy up on the way out.
        if (connected != null) {
            disconnect();
        }
        stopVpn();
    }
}