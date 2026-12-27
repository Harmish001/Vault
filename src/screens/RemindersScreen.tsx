import React, { useEffect } from "react";
import { ActivityIndicator, View } from "react-native";
import type { NativeStackScreenProps } from "@react-navigation/native-stack";
import { RootStackParamList } from "../navigation";
import { colors } from "../theme";

export default function RemindersScreen({
  navigation,
}: NativeStackScreenProps<RootStackParamList, "Reminders">) {
  useEffect(() => {
    navigation.replace("Home", { tab: "reminders" });
  }, [navigation]);

  return (
    <View style={{ flex: 1, backgroundColor: colors.bg, alignItems: "center", justifyContent: "center" }}>
      <ActivityIndicator size="small" color={colors.primary} />
    </View>
  );
}
