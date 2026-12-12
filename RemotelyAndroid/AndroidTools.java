import com.android.manifmerger.ManifestMerger2;
import com.android.manifmerger.MergingReport;
import com.android.manifmerger.ManifestSystemProperty;
import com.android.tools.profgen.ArtProfileKt;
import com.android.tools.profgen.ArtProfileSerializer;
import com.android.tools.profgen.DexDataKt;
import com.android.tools.profgen.HumanReadableProfileKt;
import com.android.tools.profgen.ObfuscationMap;
import com.android.utils.StdLogger;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

public final class AndroidTools {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("manifest")) {
            var logger = new StdLogger(StdLogger.Level.WARNING);
            var merger = ManifestMerger2.newMerger(new File(args[1]), logger, ManifestMerger2.MergeType.APPLICATION);
            merger.setOverride(ManifestSystemProperty.UsesSdk.MIN_SDK_VERSION, "34");
            merger.setOverride(ManifestSystemProperty.UsesSdk.TARGET_SDK_VERSION, "36");
            merger.withFeatures(ManifestMerger2.Invoker.Feature.REMOVE_TOOLS_DECLARATIONS);
            for (int i = 3; i < args.length; i++) merger.addLibraryManifest(new File(args[i]));
            var report = merger.merge();
            if (report.getResult().isError()) throw new IllegalStateException(report.getReportString());
            Files.writeString(Path.of(args[2]), report.getMergedDocument(MergingReport.MergedManifestKind.MERGED));
        } else {
            var rules = HumanReadableProfileKt.HumanReadableProfile(new File(args[1]), error -> {
                throw new IllegalArgumentException(error);
            });
            var apk = DexDataKt.Apk(new File(args[2]), "");
            var profile = ArtProfileKt.ArtProfile(rules, ObfuscationMap.Companion.getEmpty(), apk);
            if (profile.getProfileData().isEmpty()) throw new IllegalArgumentException("Empty ART baseline profile");
            var formats = new ArtProfileSerializer[] {ArtProfileSerializer.V0_1_5_S, ArtProfileSerializer.V0_1_0_P, ArtProfileSerializer.METADATA_0_0_2};
            for (int i = 0; i < formats.length; i++) {
                try (var stream = Files.newOutputStream(Path.of(args[i + 3]))) {
                    profile.save(stream, formats[i]);
                }
            }
        }
    }
}
