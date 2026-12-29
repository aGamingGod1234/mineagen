# Restarting the AI after a power cut (#746)

- **Problem** A power cut can leave behind the file that tells Minecraft its AI helper is still running. Deleting it on a guess risks two helpers controlling the same bots.
- **Solution** Minecraft asks the operating system whether the original supervisor or any process in the helper’s group is still present. If the answer is uncertain, the ownership files stay in place.
- **Result** In a Linux test that forcibly stopped the supervisor and helper, the replacement reached its startup code in 0 of 1 trials before and 1 of 1 after. Both files stayed intact in all four checks with failed or incomplete process information. The test used the real launcher and a small helper that recorded its own process ID.
