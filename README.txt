
QuickChat Desktop
=================

Chat and file sharing between your PC and the QuickChat Android app over Wi-Fi.

INSTALLATION (Windows)
----------------------
1. Optional: place ffmpeg.exe in this folder to enable video thumbnails and in-app video playback.
2. Run build-installer.bat. It creates dist\QuickChat-10.7.0.msi.
3. Run the MSI on any Windows PC. The installer includes its own Java runtime,
   so Java does not need to be installed on the target computer.

Build requirements (on the build PC only): JDK 21 and WiX Toolset 3.x.
If WiX 3.x is not available, run build-portable.bat instead. It creates
dist\QuickChat\QuickChat.exe, which runs without an installer.

After changing the source code, run build.bat to rebuild the jar, then build-installer.bat.

RUNNING FROM THE JAR (development)
----------------------------------
Requires Java 11 or later.  Windows: run.bat   |   Linux: ./run.sh   |   java -jar QuickChatDesktop.jar

CONNECTING
----------
1. Connect the PC and the phone to the same Wi-Fi network.
2. Open QuickChat on the phone and keep it visible.
3. Tap the phone in the chat list to open the chat (it does not connect by itself). Press "Connect" in the chat header to send the request.
   Works on a LAN / Wi-Fi / hotspot / cable with NO internet: discovery is UDP broadcast and chat is plain TCP, nothing goes through the internet.
4. Accept the request on the phone.
5. Send messages or files. Received files are saved to Downloads\QuickChat.

Desktop to desktop: install QuickChat Desktop on both PCs and put them on the same network
(LAN, Wi-Fi, or one PC's hotspot with the other joined to it). Each PC appears in the other's chat list;
click it and accept the request on the other PC.

Firewall (Windows): on the first start QuickChat asks once to be allowed through the firewall and adds
the rules by itself (UDP 45898 and TCP 45899, local network only). Click Allow, then Yes on the Windows prompt.
Manual alternative (Command Prompt as administrator):
  netsh advfirewall firewall add rule name="QuickChat UDP" dir=in action=allow protocol=UDP localport=45898 profile=any remoteip=localsubnet
  netsh advfirewall firewall add rule name="QuickChat TCP" dir=in action=allow protocol=TCP localport=45899 profile=any remoteip=localsubnet

FEATURES
--------
- Text chat with delivery and read receipts, reply quotes and message selection (copy, delete).
- File and folder transfer with progress, transfer speed and cancellation on both devices.
- Picture and video previews, grouped picture blocks and an in-app viewer.
- Shared files screen: images, videos, audio, links, APKs and documents.
- Chat list with pinning, renaming and deletion; chat history is stored locally.
- Profile name and photo; system, light and dark themes.
- Notifications and system tray support; window size and position are remembered.
- Drag and drop for files and folders; paste files or images with Ctrl+V.

SHORTCUTS
---------
Ctrl+O  Send files            Ctrl+Shift+O  Send a folder
Ctrl+B  Toggle sidebar        F11           Full screen
Ctrl+V  Paste file or image   Esc           Cancel selection / close viewer

DATA LOCATIONS
--------------
Settings and chat history:  %USERPROFILE%\.quickchat-desktop
Received files:             %USERPROFILE%\Downloads\QuickChat

