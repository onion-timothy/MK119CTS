package com.onionsoftware.mk119.commtestsuite.web;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.DeviceError;
import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorView;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.service.DeviceService;
import com.onionsoftware.mk119.commtestsuite.db.service.ErrorService;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationTargetValidator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

@Controller
public class WebController {
    private final DeviceService deviceService;
    private final SimulationService simulationService;
    private final ErrorService errorService;
    private final SimulationTargetValidator simulationTargetValidator;

    @Autowired
    public WebController(DeviceService deviceService, SimulationService simulationService,
                         ErrorService errorService, SimulationTargetValidator simulationTargetValidator) {
        this.deviceService = deviceService;
        this.simulationService = simulationService;
        this.errorService = errorService;
        this.simulationTargetValidator = simulationTargetValidator;
    }

    /** 첫 화면은 대시보드. 예전 주소 /?group= 은 장비 목록으로 보낸다. */
    @RequestMapping("/")
    public String dashboard(@RequestParam(value = "group", required = false) Integer group) {
        if (group != null) {
            return "redirect:/devices?group=" + group;
        }
        return "dashboard";
    }

    @RequestMapping("/devices")
    public String _devices(@RequestParam(value = "group", required = false) Integer group, Model model) {
        if (group != null) {
            model.addAttribute("group", group);
        } else {
            model.addAttribute("group", 1);
        }
        return "devices";
    }

    /** 새 장비. deployFrom 을 주면 그 장비의 설정을 채운 편집기를 연다(Devices 화면의 Deploy to new) */
    @RequestMapping("/addDevice")
    public String addDevice(@RequestParam(value = "deployFrom", required = false) Integer deployFrom, Model model) {
        if (deployFrom != null) model.addAttribute("deployFrom", deviceService.selectDevice(deployFrom));
        return "device_editor";
    }

    @RequestMapping("/devices/batch")
    public String batchAddDevices(@RequestParam(value = "group", required = false) Integer group, Model model) {
        model.addAttribute("group", group == null ? 1 : group);
        return "batchAddDevices";
    }

    @RequestMapping("/editDevice/{id}")
    public String editDevice(Model model, @PathVariable Integer id) {
        model.addAttribute("device", deviceService.selectDevice(id));
        return "device_editor";
    }

    @RequestMapping("/simulations")
    public String valueSimulation(@RequestParam(value = "device", required = false) Integer device, 
                                  @RequestParam(value = "simulation", required = false) Integer simulationId, 
                                  Model model) {
        if (simulationId != null) {
            Simulation simulation = simulationService.selectSimulation(simulationId);
            if (simulation != null && simulation.getDevice() != null) {
                model.addAttribute("device", simulation.getDevice().getId());
                model.addAttribute("targetSimulation", simulationId);
            } else {
                model.addAttribute("device", device != null ? device : 0);
            }
        } else if (device != null) {
            model.addAttribute("device", device);
        } else {
            model.addAttribute("device", 0);
        }
        return "simulations";
    }

    @RequestMapping("/simulations/batch")
    public String batchAddSimulations(@RequestParam("device") Integer deviceId, Model model) {
        model.addAttribute("device", deviceService.selectDevice(deviceId));
        return "batchAddSimulations";
    }

    @RequestMapping("/addSimulation/{device_id}")
    public String addSimulation(Model model, @PathVariable Integer device_id) {
        model.addAttribute("device", deviceService.selectDevice(device_id));
        return "simulation_editor";
    }

    @RequestMapping("/editSimulation/{id}")
    public String editSimulation(Model model, @PathVariable Integer id) {
        Simulation simulation = simulationService.selectSimulation(id);
        model.addAttribute("simulation", simulation);
        model.addAttribute("device", deviceService.selectDevice(simulation.getDevice().getId()));
        return "simulation_editor";
    }

    @RequestMapping("/errors")
    public String errors(@RequestParam(value = "device", required = false) Integer device, Model model) {
        if (device != null) {
            model.addAttribute("device", device);
        } else {
            model.addAttribute("device", 0);
        }
        return "errors";
    }

    @RequestMapping("/addError/{device_id}")
    public String addError(Model model, @PathVariable Integer device_id) {
        model.addAttribute("device", deviceService.selectDevice(device_id));
        return "error_editor";
    }

    @RequestMapping("/errors/batch")
    public String batchAddErrors(@RequestParam("device") Integer deviceId, Model model) {
        model.addAttribute("device", deviceService.selectDevice(deviceId));
        return "batchAddErrors";
    }

    @RequestMapping("/editError/{error_id}")
    public String editError(Model model, @PathVariable Integer error_id) {
        DeviceError error = errorService.selectErrorById(error_id);
        // 편집기는 화면에 실린 JSON 으로 읽는다. 엔터티 대신 REST 와 같은 모양(ErrorView)을 싣는다
        model.addAttribute("error", ErrorView.of(error));
        model.addAttribute("device", error.getDevice());
        return "error_editor";
    }

    @RequestMapping("/testplans")
    public String testPlans(@RequestParam(value = "plan", required = false) Integer plan, Model model) {
        model.addAttribute("selectedPlan", plan);
        return "testplans";
    }

    @RequestMapping("/testplans/new")
    public String newTestPlan(Model model) {
        model.addAttribute("planId", null);
        return "testplan_editor";
    }

    @RequestMapping("/testplans/edit/{id}")
    public String editTestPlan(@PathVariable Integer id, Model model) {
        model.addAttribute("planId", id);
        return "testplan_editor";
    }

    @RequestMapping("/testplans/batch")
    public String batchAddTestPlans() {
        return "batchAddTestPlans";
    }

    @RequestMapping("/settings")
    public String settings() {
        return "settings";
    }

    /** 프로토콜 정의 목록 — docs/PROTOCOL_ENGINE_DESIGN.md */
    @RequestMapping("/protocols")
    public String protocols(@RequestParam(value = "definition", required = false) Integer definition, Model model) {
        model.addAttribute("selectedDefinition", definition);
        return "protocols";
    }

    /** 새 정의. example 이 있으면 그 예시에서 시작한다 (/protocol-examples/{example}.json) */
    @RequestMapping("/protocols/new")
    public String newProtocol(@RequestParam(value = "example", required = false) String example, Model model) {
        model.addAttribute("definitionId", null);
        model.addAttribute("example", example);
        return "protocol_editor";
    }

    @RequestMapping("/protocols/edit/{id}")
    public String editProtocol(@PathVariable Integer id, Model model) {
        model.addAttribute("definitionId", id);
        model.addAttribute("example", null);
        return "protocol_editor";
    }

    @RequestMapping("/devices/{device_id}/serverdata")
    public String serverdata(Model model, @PathVariable Integer device_id) {
        model.addAttribute("device", deviceService.selectDevice(device_id));
        return "serverdata";
    }

    /** 저장이 실패했을 때 돌아갈 장비. 본문을 다시 읽지 못하면 null */
    private static Integer savedDeviceId(String simulationJson) {
        try {
            com.fasterxml.jackson.databind.JsonNode n = new com.fasterxml.jackson.databind.ObjectMapper().readTree(simulationJson);
            com.fasterxml.jackson.databind.JsonNode id = n.path("device").path("id");
            return id.isNumber() ? id.asInt() : null;
        } catch (Exception e) {
            return null;
        }
    }

    @RequestMapping(value = "/saveSimulation", method = org.springframework.web.bind.annotation.RequestMethod.POST)
    public String saveSimulation(@RequestParam("simulationJson") String simulationJson,
                                 org.springframework.web.servlet.mvc.support.RedirectAttributes redirect) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();
            Simulation simulation = objectMapper.readValue(simulationJson, Simulation.class);

            // 에디터 페이지도 REST 경로와 같은 target 검증을 받아야 한다.
            // 이 경로만 빠져 있으면 UI 로는 잘못된 target 이 그대로 등록된다.
            if (simulation.getDevice() != null) {
                Device simulationDevice = deviceService.selectDevice(simulation.getDevice().getId());
                String targetError = SimulationTargetValidator.intervalError(simulation.getInterval());
                if (targetError == null) targetError = simulationService.duplicateNameError(simulation, simulationDevice);
                if (targetError == null) targetError = simulationTargetValidator.validate(simulationDevice, simulation);
                if (targetError == null) targetError = simulationService.duplicateTagError(simulation, simulationDevice);
                if (targetError != null) {
                    redirect.addFlashAttribute("saveError", targetError);
                    return "redirect:/simulations?device=" + simulation.getDevice().getId();
                }
            }

            if (simulation.getId() == null) {
                simulationService.insertSimulation(simulation);
            } else {
                simulationService.updateSimulation(simulation);
            }
            return "redirect:/simulations?simulation=" + simulation.getId();
        } catch (Exception e) {
            // 화면에 알리고 그 장비의 목록으로 돌아간다. 예전에는 알림 없이 /simulations 첫 화면으로 돌아갔다
            org.slf4j.LoggerFactory.getLogger("api").error("Saving a simulation failed.", e);
            redirect.addFlashAttribute("saveError", "The simulation could not be saved. See the server log for details.");
            Integer deviceId = savedDeviceId(simulationJson);
            return deviceId == null ? "redirect:/simulations" : "redirect:/simulations?device=" + deviceId;
        }
    }
}
