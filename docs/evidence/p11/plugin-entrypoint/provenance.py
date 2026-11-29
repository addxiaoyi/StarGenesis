from pathlib import Path
import re

def check_root_extraction(original, negative):
    routes={'modelCatalog':'model','itemCatalog':'item','recipeCatalog':'recipe','settlements':'settlement',
            'labs':'lab','blueprints':'blueprint','programs':'program','radio':'radio','ecology':'ecology',
            'factory':'factory','arenas':'arena','publisherTrust':'publishers','designImports':'design'}
    def adapt(text):
        for field,route in routes.items():
            for method in ('handle','complete'):
                text=text.replace(field+'.'+method+'(',f'host.{method}("{route}", ')
        for old,new in {
            'getPluginMeta().getVersion()':'host.version()', 'labs.isAvailable()':'host.labAvailable()',
            'labs.availabilityReason()':'host.labAvailabilityReason()', 'settlements.executionEnabled()':'host.settlementEnabled()',
            'statuses.size()':'host.statuses().size()', 'inspectCapabilities()':'host.inspectCapabilities()',
            '+ stepDuration + "+"':'+ host.stepDuration() + "+"',
            '+ stepDuration + " " + budget':'+ host.stepDuration() + " " + host.budget()',
            'getServer().getOnlinePlayers()':'host.plugin().getServer().getOnlinePlayers()'
        }.items(): text=text.replace(old,new)
        return text
    body=original.split('    private boolean execute(',1)[1].split('\n    @Override public void onDisable()',1)[0]
    body=body.split('{',1)[1].rsplit('}',1)[0]
    after=negative.split('    public boolean onCommand(',1)[1].split('\n    @Override public List<String> onTabComplete(',1)[0]
    after=after.split('{',1)[1].rsplit('}',1)[0]
    assert adapt(body).strip()==after.strip(), 'Root execution extraction differs beyond host delegation'
    before=original.split('command.setTabCompleter((sender, cmd, alias, args) -> {',1)[1].split('\n            });',1)[0]
    after=negative.split('    @Override public List<String> onTabComplete(',1)[1].split('{',1)[1].rsplit('}',2)[0]
    assert adapt(before).strip()==after.strip(), 'Root completion extraction differs beyond host delegation'
    return {'rootExecution':'exact body after enumerated host delegation replacements',
            'rootCompletion':'exact body after enumerated host delegation replacements'}

if __name__=='__main__':
    r=Path(__file__).resolve().parent
    print(check_root_extraction((r/'before/StarGenesisPlugin.java').read_text(encoding='utf-8'),
       (r/'negative-21-final/source/stargenesis-paper/src/main/java/dev/stargenesis/paper/GenesisCommands.java').read_text(encoding='utf-8')))
