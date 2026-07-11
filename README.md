# E.V.T

This is a minecraft Evoker Triangulation mod, aka EVT. It uses multiple Evoker Positions and a python script, found in the /scripts folder, this allows multiple instances with the mod to communicate to one another.
Warning this is heavly vibecoded, made in like 2 days, not fully fleshed out but I wanted to release it and can always update it.

# Features
Evoker Triag: Trigonometry to guess a players position using evokers. Example video will be provided later, along with maybe machine schematics. At the moment this is a basic mod that will take the multiple coordinates of the evokers. On a small scale you can use 2 evokers in the same area(you should move them like 18-24 blocks apart, either side of the communicating one) and use the local. Local will often return parrelel lines because it only works in short distances. Note the evokers only have around 65,500 amount of presicion in the fangs rotation for the player. recomended setups should be 3 setups evenly spaced in a triangle shape around the world. Remember you have to move wind charges that distance.

Owners: By far the best feature, lets you keep track of the wind charge explosions, through all working entities/projectiles like Crystals, Ender Pearls, Tnt and Other Wind Charges. It uses client side reading of vanilla movements to take guess's on what the entity owner of the windcharge is. 

# Knows
use .evt to open the gui without a keybind
use .set nearest windcharge [player name] to change who the unknown/ known windcharge is registered too
Default keybind for opening gui should be right shift (you can change it in the keybinds page under controls)

# Limitations
Triangulation Can only be as accurate as the angles, the farther out the wb the more possibilities for mistakes. With 2 at either world border you get around a 2-10k block radius. Medicore at best. With 3 You can get presicion of 500 blocks on a 30 million by 30 million border but they have to be spaced out at the exact middle axis for that accurate of prosicion. 
From testing, works on Vanilla, Paper, Fabric, sadly not folia. Owner tags should still register on folia but are called to a different class and if the player leaves the folia region the owner uuid is returned as null anytime it is called. So no 2b2t or donut smp coord exploit. 
If someone is using a hackclient you can easily spoof 

# Advantages
It is literally a coord exploit in vanilla, Ill release video documentation but realistically speaking all you need to do is be able to snipe the players owner uuid by placing a floating wind charge and having them explode a item near by.

# Game Linking
I used Python, you have to open the txt and forward the file directorys. it is located in /scripts 
Change the config in there for a discord webhook, Name, etc.

# Compiling
Open a shell/command prompt
Clone the repository with something like:
git clone "https://github.com/ChessJames/EvokerTriangulation"
In the project folder run gradlew build or ./gradlew build
The built jar file will be in build/libs/

it is also precompiled in the releases section

# Credits
Claude(Im sorry to all woke people)
https://www.youtube.com/watch?v=V5WX3fgwMPU&t video by bow, really good movement of wind charge design, capture designs etc, was my inspo to make look into player tracking capabilities.
https://www.youtube.com/shorts/bKcrxAydfbk video by 07km, evoker tech was crazy, talked to him on discord about it

use my code however you like, skid, fork it, idc it is Ai generated. 

# Video documentation
Unlisted test video showing off some basic stuff, no triangulation actually shown, Ill upload smth demontrating it later on(ghost wind charges are a server client desync not present on most other servers, just a via version thing)
https://www.youtube.com/watch?v=zW80m3Nka_A 