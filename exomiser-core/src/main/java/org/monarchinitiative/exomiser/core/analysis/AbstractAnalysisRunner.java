/*
 * The Exomiser - A tool to annotate and prioritize genomic variants
 *
 * Copyright (c) 2016-2021 Queen Mary University of London.
 * Copyright (c) 2012-2016 Charité Universitätsmedizin Berlin and Genome Research Ltd.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.monarchinitiative.exomiser.core.analysis;

import de.charite.compbio.jannovar.mendel.ModeOfInheritance;
import org.monarchinitiative.exomiser.core.analysis.sample.PedigreeSampleValidator;
import org.monarchinitiative.exomiser.core.analysis.sample.Sample;
import org.monarchinitiative.exomiser.core.analysis.score.*;
import org.monarchinitiative.exomiser.core.analysis.acmg.*;
import org.monarchinitiative.exomiser.core.filters.*;
import org.monarchinitiative.exomiser.core.genome.*;
import org.monarchinitiative.exomiser.core.model.*;
import org.monarchinitiative.exomiser.core.pedigree.Pedigree;
import org.monarchinitiative.exomiser.core.prioritisers.Prioritiser;
import org.monarchinitiative.exomiser.core.prioritisers.PriorityType;
import org.monarchinitiative.exomiser.core.prioritisers.model.InheritanceMode;
import org.monarchinitiative.phenol.ontology.data.TermId;
import org.p2gx.boqa.core.PatientData;
import org.p2gx.boqa.core.analysis.BoqaBlendedExomiserAnalyser;
import org.p2gx.boqa.core.analysis.CandidateResult;
import org.p2gx.boqa.core.analysis.PatientAnalysisResult;
import org.p2gx.boqa.core.diseases.TargetDisease;
import org.p2gx.boqa.core.output.JsonResultWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static java.util.stream.Collectors.toConcurrentMap;
import static java.util.stream.Collectors.toSet;

/**
 * @author Jules Jacobsen <jules.jacobsen@sanger.ac.uk>
 */
abstract class AbstractAnalysisRunner implements AnalysisRunner {

    private static final Logger logger = LoggerFactory.getLogger(AbstractAnalysisRunner.class);

    private final GenomeAnalysisService genomeAnalysisService;
    private final BlendedBoqa blendedBoqa;

    protected final VariantFilterRunner variantFilterRunner;
    private final GeneFilterRunner geneFilterRunner;

    protected AbstractAnalysisRunner(GenomeAnalysisService genomeAnalysisService, VariantFilterRunner variantFilterRunner, GeneFilterRunner geneFilterRunner) {
        this(genomeAnalysisService, variantFilterRunner, geneFilterRunner, null);
    }

    protected AbstractAnalysisRunner(GenomeAnalysisService genomeAnalysisService, VariantFilterRunner variantFilterRunner,
                                     GeneFilterRunner geneFilterRunner,
                                     BlendedBoqa blendedBoqa) {
        this.genomeAnalysisService = genomeAnalysisService;
        this.variantFilterRunner = variantFilterRunner;
        this.geneFilterRunner = geneFilterRunner;
        this.blendedBoqa = blendedBoqa;
    }

    @Override
    public AnalysisResults run(Sample sample, Analysis analysis) {
        // This is a critical step. It will validate that all the relevant information is present for the specified steps.
        AnalysisSampleValidator.validate(sample, analysis);

        logger.info("Validating sample input data");
        // all the sample-related bits, might be worth encapsulating
        Path vcfPath = sample.vcfPath();
        VcfReader vcfReader = vcfPath == null ? new NoOpVcfReader() : new VcfFileReader(vcfPath);
        // n.b. this next block will safely handle a null VCF file
        VariantFactory variantFactory = new VariantFactoryImpl(genomeAnalysisService.getVariantAnnotator(), vcfReader);

        List<String> sampleNames = vcfReader.readSampleIdentifiers();
        String probandIdentifier = SampleIdentifiers.checkProbandIdentifier(sample.probandSampleName(), sampleNames);
        Pedigree validatedPedigree = PedigreeSampleValidator.validate(sample.pedigree(), probandIdentifier, sampleNames);
        InheritanceModeOptions inheritanceModeOptions = analysis.inheritanceModeOptions();

        InheritanceModeAnnotator inheritanceModeAnnotator = new InheritanceModeAnnotator(validatedPedigree, inheritanceModeOptions);

        // now run the analysis on the sample
        if (sample.hasVcf()) {
            int vcfGenotypePosition = SampleIdentifiers.samplePosition(probandIdentifier, sampleNames);
            logger.info("Running analysis for proband {} (sample {} in VCF) from samples: {}. Using coordinates for genome assembly {}.", probandIdentifier, vcfGenotypePosition, sampleNames, sample.genomeAssembly());
        } else {
            logger.info("Running analysis for proband {} without VCF", probandIdentifier);
        }
        Instant timeStart = Instant.now();
        //soo many comments - this is a bad sign that this is too complicated.
        Map<String, Gene> allGenes = makeKnownGenes();
        List<VariantEvaluation> variantEvaluations = new ArrayList<>();

        // How Exomiser uses the input sample data will depend on the analysis steps provided. These are grouped by
        // function (variant filter, gene filter, prioritiser) as an AnalysisGroup. Only a variant filter step/group
        // will trigger the VCF to be loaded and analysed.
        boolean variantsLoaded = false;
        List<AnalysisGroup> analysisStepGroups = AnalysisGroup.groupAnalysisSteps(analysis.analysisSteps());
        logWarningIfSubOptimalAnalysisSumbitted(analysisStepGroups);
        for (AnalysisGroup analysisGroup : analysisStepGroups) {
            // This is admittedly pretty confusing code and I'm sorry. It's easiest to follow if you turn on debugging.
            // The analysis steps are run in groups of VARIANT_FILTER, GENE_ONLY_DEPENDENT or INHERITANCE_MODE_DEPENDENT
            logger.debug("Running group: {}", analysisGroup);
            if (analysisGroup.isVariantFilterGroup() && !variantsLoaded) {
                // Variants take up 99% of all the memory in an analysis - this scales approximately linearly with the
                //  sample size so for whole genomes this is best run as a stream to filter out the unwanted variants
                //  with as many filters as possible in one go
                variantEvaluations = loadAndFilterVariants(variantFactory, probandIdentifier, allGenes, analysisGroup, analysis);
                // This is done here as there are GeneFilter steps which may require Variants in the genes, or the
                //  InheritanceModeDependent steps which definitely need them...
                assignVariantsToGenes(variantEvaluations, allGenes);
                variantsLoaded = true;
            } else {
                runSteps(analysis, analysisGroup, sample.hpoIds(), new ArrayList<>(allGenes.values()), inheritanceModeAnnotator);
            }
        }

        List<FilterResultCount> filterResultCounts = collectFilterCounts(analysis.analysisSteps());

        if (!filterResultCounts.isEmpty()) {
            logger.info("Variant filter stats are:");
            filterResultCounts.forEach(filterStat -> logger.info("{}: pass={} fail={}",
                    filterStat.filterType(), filterStat.passCount(), filterStat.failCount()));
        }

        // If no variant steps have been run and there is a VCF present, don't load it here - See issues #129, #478
        List<Gene> genesToScore = variantsLoaded ? getGenesWithVariants(allGenes) : allGenes.values().stream().filter(genesToScore()).toList();
        GeneScorer geneScorer = buildGeneScorer(sample, analysis, genesToScore, probandIdentifier, inheritanceModeAnnotator);

        logger.info("Scoring genes");
        List<Gene> genes = geneScorer.scoreGenes(genesToScore);
        logger.info("Length of List<Gene>: {}", genes.size());

        // TODO: Ask Jules. This void function has as a side effect writing blended BOQA results to some file
        //  it should probably hand off results to AnalysisResults somehow...?
        runBlendedBoqa(analysis, sample, genes);

        List<VariantEvaluation> variants = variantsLoaded ? getFinalVariantList(variantEvaluations) : List.of();

        logger.info("Analysed sample {} with {} genes containing {} filtered variants", probandIdentifier, genes.size(), variants.size());
        AnalysisResults analysisResults = AnalysisResults.builder()
                .filterCounts(filterResultCounts)
                .sample(sample)
                .analysis(analysis)
                .sampleNames(sampleNames)
                .genes(genes)
                .variantEvaluations(variants)
                .build();

        Duration duration = Duration.between(timeStart, Instant.now());
        long ms = duration.toMillis();
        String formatted = AnalysisDurationFormatter.format(duration);
        logger.info("Finished analysis in {} ({} ms)", formatted, ms);
        return analysisResults;
    }

    private GeneScorer buildGeneScorer(Sample sample, Analysis analysis, List<Gene> genesToScore, String probandIdentifier, InheritanceModeAnnotator inheritanceModeAnnotator) {
        CombinedScorePvalueCalculator combinedScorePvalueCalculator = buildCombinedScorePvalueCalculator(sample, analysis, genesToScore.size());

        AcmgEvidenceAssigner acmgEvidenceAssigner = new Acmg2015EvidenceAssigner(probandIdentifier, inheritanceModeAnnotator.getPedigree(), genomeAnalysisService);
        AcmgAssignmentCalculator acmgAssignmentCalculator = new AcmgAssignmentCalculator(acmgEvidenceAssigner, new Acmg2020PointsBasedClassifier());

        return new RawScoreGeneScorer(probandIdentifier, sample.sex(), inheritanceModeAnnotator, combinedScorePvalueCalculator, acmgAssignmentCalculator);
    }

    private List<FilterResultCount> collectFilterCounts(List<AnalysisStep> analysisSteps) {
        // build filter counts
        List<FilterType> filterStepTypes = analysisSteps.stream()
                .filter(Filter.class::isInstance)
                .map(step -> ((Filter<?>) step).filterType())
                .toList();

        Map<FilterType, FilterResultCount> filterCountsByType = new EnumMap<>(FilterType.class);
        // add all the filter counts from the gene and variant filter runners to the map
        variantFilterRunner.filterCounts().forEach(filterCount -> filterCountsByType.put(filterCount.filterType(), filterCount));
        geneFilterRunner.filterCounts().forEach(filterCount -> filterCountsByType.put(filterCount.filterType(), filterCount));

        return filterStepTypes.stream()
                .map(filterCountsByType::get)
                .filter(Objects::nonNull)
                .toList();
    }

    private void logWarningIfSubOptimalAnalysisSumbitted(List<AnalysisGroup> analysisStepGroups) {
        boolean hasPrioritiserStep = false;
        boolean hasVariantFilterStep = false;
        for (AnalysisGroup analysisGroup : analysisStepGroups) {
            if (analysisGroup.isVariantFilterGroup()) {
                hasVariantFilterStep = true;
            }
            if (analysisGroup.hasPrioritiserStep()) {
                hasPrioritiserStep = true;
            }
        }
        if (!hasPrioritiserStep) {
            logger.warn("RUNNING AN ANALYSIS WITHOUT ANY PHENOTYPE PRIORITISATION WILL LEAD TO SUB-OPTIMAL RESULTS!");
        }
        if (!hasVariantFilterStep) {
            logger.warn("RUNNING AN ANALYSIS WITHOUT ANY VARIANT FILTERING WILL LEAD TO SUB-OPTIMAL RESULTS!");
        }
    }

    private CombinedScorePvalueCalculator buildCombinedScorePvalueCalculator(Sample sample, Analysis analysis, int numFilteredGenes) {
        var prioritiser = analysis.mainPrioritiser();
        List<Gene> knownGenes = genomeAnalysisService.getKnownGenes();
        return prioritiser == null ? CombinedScorePvalueCalculator.withRandomScores(0, knownGenes.size(), numFilteredGenes) : CombinedScorePvalueCalculator.of(0, prioritiser, sample.hpoIds(), knownGenes, numFilteredGenes);
    }

    /**
     * @return a map of genes indexed by gene symbol.
     */
    private Map<String, Gene> makeKnownGenes() {
        return genomeAnalysisService.getKnownGenes()
                .parallelStream()
                .collect(toConcurrentMap(Gene::geneSymbol, Function.identity()));
    }

    private List<VariantEvaluation> loadAndFilterVariants(VariantFactory variantFactory, String probandIdentifier, Map<String, Gene> allGenes, AnalysisGroup analysisGroup, Analysis analysis) {
        GeneReassigner geneReassigner = createNonCodingVariantGeneReassigner(analysis, allGenes);
        List<VariantFilter> variantFilters = prepareVariantFilterSteps(analysis, analysisGroup);

        List<VariantEvaluation> filteredVariants;
        VariantLogger variantLogger = new VariantLogger();

        // this can be done using parallel which dramatically reduces runtime at the expense of RAM and
        //  inability to scale past one job running on one machine
        try (Stream<VariantEvaluation> variantStream = variantFactory.createVariantEvaluations()) {
            filteredVariants = variantStream
//                        .parallel()
                    .peek(variantLogger.logLoadedAndPassedVariants())
                    .filter(isObservedInProband(probandIdentifier))
                    .map(geneReassigner::reassignRegulatoryAndNonCodingVariantAnnotations)
                    .map(flagWhiteListedVariants())
                    .filter(isAssociatedWithKnownGene(allGenes))
                    .filter(runVariantFilters(variantFilters))
                    .peek(variantLogger.countPassedVariant())
                    .toList();
        }
        variantLogger.logResults();
        return filteredVariants;
    }

    // TODO: might be worth pulling out into an AnalysisSupport class or adding to the GenomeAnalysisService?
    private GeneReassigner createNonCodingVariantGeneReassigner(Analysis analysis, Map<String, Gene> allGenes) {
        ChromosomalRegionIndex<TopologicalDomain> tadIndex = genomeAnalysisService.getTopologicallyAssociatedDomainIndex();
        PriorityType mainPriorityType = analysis.mainPrioritiserType();
        return new GeneReassigner(mainPriorityType, allGenes, tadIndex);
    }

    // TODO: might be worth pulling out into an AnalysisSupport class
    private List<VariantFilter> prepareVariantFilterSteps(Analysis analysis, AnalysisGroup analysisGroup) {
        logger.info("Filtering variants with:");
        List<VariantFilter> list = new ArrayList<>();
        for (AnalysisStep analysisStep : analysisGroup.analysisSteps()) {
            if (analysisStep instanceof VariantFilter variantFilter) {
                logger.info("{}", variantFilter);
                VariantFilter wrappedFilter = wrapWithFilterDataProvider(variantFilter, analysis);
                list.add(wrappedFilter);
            }
        }
        return list;
    }

    private VariantFilter wrapWithFilterDataProvider(VariantFilter variantFilter, Analysis analysis) {
        if (variantFilter instanceof FrequencyFilter || variantFilter instanceof KnownVariantFilter) {
            logger.info("Wrapping {} with VariantDataProvider for sources {}", variantFilter, analysis.frequencySources());
            return new FrequencyDataProvider(genomeAnalysisService, analysis.frequencySources(), variantFilter);
        }
        if (variantFilter instanceof PathogenicityFilter) {
            logger.info("Wrapping {} with VariantDataProvider for sources {}", variantFilter, analysis.pathogenicitySources());
            return new PathogenicityDataProvider(genomeAnalysisService, analysis.pathogenicitySources(), variantFilter);
        }
        return variantFilter;
    }

    private Predicate<VariantEvaluation> isObservedInProband(String probandId) {
        // gnomAD high quality criteria: (GQ >= 20, DP >= 10, and have now added: allele balance > 0.2 for heterozygote genotypes)
        return variantEvaluation -> {
            SampleGenotype probandGenotype = variantEvaluation.sampleGenotype(probandId);
            // Getting a SampleGenotype.empty() really shouldn't happen, as the samples and pedigree should have been checked previously
            // only add VariantEvaluation where the proband has an ALT allele (OTHER_ALT should be present as an ALT in another VariantEvaluation)
            return probandGenotype.calls().contains(AlleleCall.ALT);
        };
    }

    private UnaryOperator<VariantEvaluation> flagWhiteListedVariants() {
        return variantEvaluation -> {
            if (genomeAnalysisService.variantIsWhiteListed(variantEvaluation)) {
                variantEvaluation.setWhiteListed(true);
            }
            return variantEvaluation;
        };
    }

    /**
     * Defines the filtering behaviour of the runner when performing the initial load and filter of variants. Allows the
     * concrete runner to define whether a variant should pass or fail depending on the gene or status of the gene it is
     * assigned to.
     *
     * @param genes
     * @return
     */
    abstract Predicate<VariantEvaluation> isAssociatedWithKnownGene(Map<String, Gene> genes);

    /**
     * Defines the filtering behaviour of the runner when performing the initial load and filter of variants. Allows the
     * concrete runner to define whether a variant should pass or fail when running the variant through the variant
     * filters defined in the variant filter group, or the initial group if there are more than one.
     *
     * @param variantFilters
     * @return
     */
    abstract Predicate<VariantEvaluation> runVariantFilters(List<VariantFilter> variantFilters);

    protected abstract Predicate<Gene> genesToScore();

    private void assignVariantsToGenes(List<VariantEvaluation> variantEvaluations, Map<String, Gene> allGenes) {
        for (VariantEvaluation variantEvaluation : variantEvaluations) {
            Gene gene = allGenes.get(variantEvaluation.geneSymbol());
            if (gene != null) {
                // It is possible that the gene could be null if no filters have been run and the variant isn't assigned
                // to a known gene (gene symbol  is '.')
                gene.addVariant(variantEvaluation);
            }
        }
    }

    /**
     * @param allGenes
     * @return
     */
    protected List<Gene> getGenesWithVariants(Map<String, Gene> allGenes) {
        return allGenes.values().stream().filter(Gene::hasVariants).toList();
    }

    abstract List<VariantEvaluation> getFinalVariantList(List<VariantEvaluation> variants);

    //might this be a nascent class waiting to get out here?
    private void runSteps(Analysis analysis, AnalysisGroup analysisGroup, List<String> hpoIds, List<Gene> genes, InheritanceModeAnnotator inheritanceModeAnnotator) {
        boolean inheritanceModesCalculated = false;
        for (AnalysisStep analysisStep : analysisGroup.analysisSteps()) {
            if (!inheritanceModesCalculated && analysisStep.isInheritanceModeDependent()) {
                analyseGeneCompatibilityWithInheritanceMode(genes, inheritanceModeAnnotator);
                inheritanceModesCalculated = true;
            }
            runStep(analysis, analysisStep, hpoIds, genes);
        }
    }

    private void analyseGeneCompatibilityWithInheritanceMode(List<Gene> genes, InheritanceModeAnnotator inheritanceModeAnnotator) {
        logger.info("Checking inheritance mode compatibility with {} for genes which passed filters", inheritanceModeAnnotator
                .getDefinedModes());
        InheritanceModeAnalyser inheritanceModeAnalyser = new InheritanceModeAnalyser(inheritanceModeAnnotator);
        inheritanceModeAnalyser.analyseInheritanceModes(genes);
    }

    private void runStep(Analysis analysis, AnalysisStep analysisStep, List<String> hpoIds, List<Gene> genes) {
        switch (analysisStep) {
            case VariantFilter variantFilter -> {
                VariantFilter filter = wrapWithFilterDataProvider(variantFilter, analysis);
                runVariantFilterStep(filter, genes);
            }
            case GeneFilter geneFilter -> runGeneFilterStep(geneFilter, genes);
            case Prioritiser<?> prioritiser -> runPrioritiserStep(prioritiser, hpoIds, genes);
            case null, default -> {
                // do nothing
            }
        }
    }

    private void runVariantFilterStep(VariantFilter variantFilter, List<Gene> genes) {
        logger.info("Running VariantFilter: {}", variantFilter);
        for (Gene gene : genes) {
            variantFilterRunner.run(variantFilter, gene.variantEvaluations());
        }
    }

    private void runGeneFilterStep(GeneFilter geneFilter, List<Gene> genes) {
        logger.info("Running GeneFilter: {}", geneFilter);
        geneFilterRunner.run(geneFilter, genes);
    }

    private void runPrioritiserStep(Prioritiser<?> prioritiser, List<String> hpoIds, List<Gene> genes) {
        logger.info("Running Prioritiser: {}", prioritiser);
        prioritiser.prioritizeGenes(hpoIds, genes);
    }

    private void runBlendedBoqa(Analysis analysis, Sample sample, List<Gene> genes) {
        if (!analysis.postScoringBlendedBoqa()) {
            return;
        }
        if (blendedBoqa == null) {
            throw new IllegalStateException("Post-scoring blended BOQA support has not been configured");
        }

        List<TargetDisease.PhenotypeAndGene> targetDiseases = getBlendedBoqaTargetDiseases(genes);
        logger.info("Post-scoring blended BOQA: {} target diseases from {} scored genes", targetDiseases.size(), genes.size());

        PatientData patientData = PatientData.fromObservedHpoTermList(sample.probandSampleName(), sample.hpoIds());
        BoqaBlendedExomiserAnalyser analyser = new BoqaBlendedExomiserAnalyser(
                blendedBoqa.hpo(), blendedBoqa.hpoDiseases());
        List<CandidateResult> candidateResults = analyser.computeBlendedBoqaResults(patientData, targetDiseases);

        logger.info("Post-scoring blended BOQA: {} candidate results", candidateResults.size());
        PatientAnalysisResult patientAnalysisResult = new PatientAnalysisResult(patientData, candidateResults);

        // TODO the code below writes the blended BOQA results to a hidden directory in the user's home.
        //  This should really be collected in an AnalysisResult, probably
        Path outputDir = Path.of(System.getProperty("user.home"))
                .resolve(".boqa_exomiser_run")
                // TODO this is a hack to name different runs from the terminal
                .resolve(System.getenv("EXOBOQA_RUN_ID"))
                .resolve("single_result_files");

        Path outputFile = outputDir.resolve(patientData.getID() + "_post_scoring.json");

        try {
            Files.createDirectories(outputDir);
            new JsonResultWriter().writeResults(
                    List.of(patientAnalysisResult),
                    null,
                    null,
                    null,
                    null,
                    outputFile,
                    false);
        } catch (IOException e) {
            throw new RuntimeException("Failed to write results to " + outputFile, e);
        }
    }

    private List<TargetDisease.PhenotypeAndGene> getBlendedBoqaTargetDiseases(List<Gene> genes) {
        List<TargetDisease.PhenotypeAndGene> targetDiseases = new ArrayList<>();

        for (Gene gene : genes) {
            for (var disease : blendedBoqa.priorityService()
                    .getDiseaseDataAssociatedWithGeneId(gene.entrezGeneId())) {

                // TODO is this OK?
                if (!disease.diseaseId().startsWith("OMIM")){
                    continue;
                }

                for (ModeOfInheritance modeOfInheritance : disease.inheritanceMode().toModeOfInheritance()) {

                    var geneScore = gene.geneScoreForMode(modeOfInheritance);
                    double variantScore = geneScore.variantScore();

                    logger.debug(
                            "BLENDED BOQA GENE: {} MOI: {} variantScore: {}",
                            gene.geneSymbol(),
                            modeOfInheritance,
                            variantScore
                    );

                    if (!geneCompatibleWithInheritanceMode(
                            gene,
                            disease.inheritanceMode(),
                            modeOfInheritance)
                            // TODO should this be a configurable parameter?
                            || variantScore < 0.9) {
                        continue;
                    }

                    targetDiseases.add(new TargetDisease.PhenotypeAndGene(
                            disease.diseaseId(),
                            disease.diseaseName(),
                            gene.geneId(),
                            gene.geneSymbol(),
                            disease.phenotypeIds().stream()
                                    .map(TermId::of)
                                    .collect(toSet())));
                }
            }
        }
        return targetDiseases;
    }



    private boolean geneCompatibleWithInheritanceMode(Gene gene, InheritanceMode inheritanceMode,
                                                      ModeOfInheritance currentMode) {
        if (gene.compatibleInheritanceModes().isEmpty() || inheritanceMode == InheritanceMode.UNKNOWN) {
            return true;
        }
        return gene.isCompatibleWith(currentMode) && inheritanceMode.isCompatibleWith(currentMode);
    }

    /**
     * Utility class for logging numbers of processed and passed variants.
     */
    private static class VariantLogger {
        private final AtomicInteger loaded = new AtomicInteger();
        private final AtomicInteger passed = new AtomicInteger();

        private Consumer<VariantEvaluation> logLoadedAndPassedVariants() {
            return variantEvaluation -> {
                loaded.incrementAndGet();
                if (loaded.get() % 100000 == 0) {
                    logger.info("Loaded {} variants - {} passed variant filters...", loaded.get(), passed.get());
                }
            };
        }

        private Consumer<VariantEvaluation> countPassedVariant() {
            return variantEvaluation -> {
                if (variantEvaluation.passedFilters()) {
                    passed.incrementAndGet();
                }
            };
        }

        void logResults() {
            logger.info("Loaded {} variants - {} passed variant filters", loaded.get(), passed.get());
        }
    }
}
