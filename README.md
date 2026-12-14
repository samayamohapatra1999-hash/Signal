# SignalDesk Android Companion (Read-Only Screen Feed)

Ye native Android Studio (Kotlin) project phone ki screen (Pocket Option 1M chart) ke frames SignalDesk web app ko bhejta hai.

## Zaroori Safety & Privacy Notes
- Ye app **sirf screen frames** bhejta hai. Ye kabhi koi trade place nahi karta aur na hi broker ke controls ko touch karta hai.
- Password, OTP, account balance ya payment screen kholne se **pehle Pause Sharing** zaroor dabayein.
- Pause Sharing, Resume aur Stop buttons app ke andar bhi hain aur notification bar mein bhi.

## Kaise Build Karein
1. Is ZIP ko unzip karein.
2. Android Studio (Ladybug / Koala ya naya) mein `SignalDeskCompanion` folder open karein.
3. Gradle sync hone dein, phir apna Android phone (Android 10+ recommended) USB se connect karein ya APK build karein (`Build > Build Bundle(s) / APK(s) > Build APK(s)`).
4. App open karein, SignalDesk web app ke "Pair Android Companion" panel se **Server URL** aur **Pairing Code (SD-xxxx)** copy karke paste karein.
5. **Pair Device** dabayein, phir **Start Sharing** dabayein aur screen capture permission dein.
